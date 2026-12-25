package app.kyrn.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager as AndroidNotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import app.kyrn.KyrnActivity
import app.kyrn.R
import app.kyrn.model.ChatMessage
import app.kyrn.model.ChatMessageType
import app.kyrn.services.ContactStore
import app.kyrn.util.KyrnConstants
import app.kyrn.util.KyrnConstants.toHex
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * Clean-room notification manager for Kyrn (pure MPL-2.0).
 *
 * Security invariants:
 * - DM channel uses `VISIBILITY_PRIVATE` with generic `"New message"` public lock-screen copy.
 * - Generates a fresh 256-bit `SecureRandom` token per process, attached to every internal
 *   `PendingIntent` and verified in constant time with [MessageDigest.isEqual].
 * - Validates every peer/conversation ID (trimmed, non-empty, <= 128 chars, zero ISO controls).
 * - Clears all notifications and in-memory pending state on account reset / panic wipe.
 */
class KyrnNotifier(
    private val context: Context,
    private val compat: NotificationManagerCompat = NotificationManagerCompat.from(context.applicationContext),
    createChannels: Boolean = true
) {
    private val appContext = context.applicationContext ?: context
    private val systemManager =
        appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? AndroidNotificationManager

    private val lock = Any()
    private val pendingByPeer = LinkedHashMap<String, Int>()
    @Volatile
    private var appInBackground = false
    @Volatile
    private var activePeerId: String? = null

    init {
        if (createChannels) {
            ensureChannels(appContext, systemManager)
        }
        synchronized(liveInstances) {
            liveInstances.add(this)
        }
    }

    fun setAppBackgroundState(inBackground: Boolean) {
        appInBackground = inBackground
    }

    fun setCurrentPrivateChatPeer(peerID: String?) {
        activePeerId = peerID?.let(::sanitizePeerId)?.let(ContactStore::canonicalConversationId)
    }

    fun showPrivateMessageNotification(
        senderPeerID: String,
        senderNickname: String,
        messageContent: String
    ) {
        val canonical = sanitizePeerId(senderPeerID)?.let(ContactStore::canonicalConversationId) ?: return
        if (!appInBackground && activePeerId?.equals(canonical, ignoreCase = true) == true) {
            return
        }
        if (!canPostNotifications(appContext)) return
        ensureChannels(appContext, systemManager)

        val count = synchronized(lock) {
            if (pendingByPeer.size >= MAX_PENDING_PEERS && !pendingByPeer.containsKey(canonical)) {
                val eldest = pendingByPeer.entries.firstOrNull()?.key
                if (eldest != null) pendingByPeer.remove(eldest)
            }
            val next = (pendingByPeer[canonical] ?: 0) + 1
            pendingByPeer[canonical] = next
            next
        }

        val safeSender = senderNickname.trim().take(MAX_SENDER_CHARS).ifEmpty { "New message" }
        val safePreview = messageContent.trim().take(KyrnConstants.Limits.MAX_PREVIEW_CHARS)
            .ifEmpty { "New message" }
        val publicNotification = NotificationCompat.Builder(appContext, DM_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(PUBLIC_TITLE)
            .setContentText(PUBLIC_BODY)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()

        val openIntent = buildOpenChatPendingIntent(appContext, canonical)
        val markReadIntent = buildMarkReadPendingIntent(appContext, canonical)

        val notification = NotificationCompat.Builder(appContext, DM_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(safeSender)
            .setContentText(if (count > 1) "$safePreview ($count)" else safePreview)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicNotification)
            .setAutoCancel(true)
            .setContentIntent(openIntent)
            .addAction(0, "Mark read", markReadIntent)
            .build()

        runCatching { compat.notify(dmNotificationId(canonical), notification) }
    }

    fun showVerificationNotification(
        title: String,
        body: String,
        peerID: String? = null,
        notificationId: Int? = null
    ) {
        if (!canPostNotifications(appContext)) return
        ensureChannels(appContext, systemManager)

        val safeTitle = title.trim().take(MAX_SENDER_CHARS).ifEmpty { PUBLIC_TITLE }
        val safeBody = body.trim().take(KyrnConstants.Limits.MAX_PREVIEW_CHARS).ifEmpty { PUBLIC_BODY }
        val safePeer = peerID?.let(::sanitizePeerId)?.let(ContactStore::canonicalConversationId)
        val id = notificationId ?: verificationNotificationId(safePeer)

        val publicNotification = NotificationCompat.Builder(appContext, DM_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(PUBLIC_TITLE)
            .setContentText(PUBLIC_BODY)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()

        val builder = NotificationCompat.Builder(appContext, DM_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(safeTitle)
            .setContentText(safeBody)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicNotification)
            .setAutoCancel(true)

        if (safePeer != null) {
            builder.setContentIntent(buildOpenChatPendingIntent(appContext, safePeer))
        }
        runCatching { compat.notify(id, builder.build()) }
    }

    fun clearForConversation(canonicalId: String) {
        synchronized(lock) {
            pendingByPeer.remove(canonicalId)
        }
        runCatching { compat.cancel(dmNotificationId(canonicalId)) }
    }

    fun clearAll() {
        synchronized(lock) {
            pendingByPeer.clear()
            activePeerId = null
        }
        runCatching { compat.cancelAll() }
    }

    companion object {
        const val DM_CHANNEL_ID = "kyrn_dm"
        const val SYNC_CHANNEL_ID = "kyrn_sync_status"
        const val SYNC_NOTIFICATION_ID = 4101

        private const val PUBLIC_TITLE = "Kyrn"
        private const val PUBLIC_BODY = "New message"
        private const val MAX_PENDING_PEERS = 64
        private const val MAX_SENDER_CHARS = 64
        private const val DM_ID_OFFSET = 20_000
        private const val VERIFY_ID_OFFSET = 1_100_000
        private const val ID_RANGE = 1_000_000

        private fun generateInternalToken(): String {
            val bytes = ByteArray(32)
            SecureRandom().nextBytes(bytes)
            return bytes.toHex()
        }

        private val internalIntentTokenRef = AtomicReference(generateInternalToken())

        internal val INTERNAL_INTENT_TOKEN: String
            get() = internalIntentTokenRef.get()

        private val liveInstances: MutableSet<KyrnNotifier> =
            Collections.newSetFromMap(WeakHashMap())

        internal fun isValidInternalToken(
            candidate: String?,
            expected: String = INTERNAL_INTENT_TOKEN
        ): Boolean {
            if (candidate.isNullOrEmpty() || expected.isEmpty()) return false
            return MessageDigest.isEqual(
                candidate.toByteArray(Charsets.UTF_8),
                expected.toByteArray(Charsets.UTF_8)
            )
        }

        internal fun sanitizePeerId(raw: String?): String? {
            val trimmed = raw?.trim() ?: return null
            if (trimmed.isEmpty() || trimmed.length > KyrnConstants.Intents.MAX_PEER_ID_CHARS) {
                return null
            }
            if (trimmed.any { it.isISOControl() }) return null
            return trimmed
        }

        fun buildPrivateMessagePreview(message: ChatMessage): String {
            val raw = when (message.type) {
                ChatMessageType.Image -> "Sent a photo"
                ChatMessageType.Payment -> "Sent a payment"
                ChatMessageType.Text -> message.content
            }
            return raw.trim().take(KyrnConstants.Limits.MAX_PREVIEW_CHARS)
        }

        fun ensureChannels(
            context: Context,
            systemManager: AndroidNotificationManager? =
                context.getSystemService(Context.NOTIFICATION_SERVICE) as? AndroidNotificationManager
        ) {
            val manager = systemManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val dmChannel = NotificationChannel(
                    DM_CHANNEL_ID,
                    "Direct Messages",
                    AndroidNotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Private direct message alerts"
                    lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                }
                val syncChannel = NotificationChannel(
                    SYNC_CHANNEL_ID,
                    "Nearby Sync",
                    AndroidNotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Ongoing Bluetooth nearby sync status"
                    setShowBadge(false)
                    lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                }
                runCatching { manager.createNotificationChannel(dmChannel) }
                runCatching { manager.createNotificationChannel(syncChannel) }
            }
        }

        fun buildOngoingSyncNotification(
            context: Context,
            pausedReason: String? = null
        ): Notification {
            val app = context.applicationContext ?: context
            ensureChannels(app)
            val openAppIntent = Intent(app, KyrnActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(KyrnConstants.Intents.EXTRA_INTERNAL_TOKEN, INTERNAL_INTENT_TOKEN)
            }
            val openPending = PendingIntent.getActivity(
                app,
                SYNC_NOTIFICATION_ID,
                openAppIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val stopIntent = Intent(app, NotifActionReceiver::class.java).apply {
                action = KyrnConstants.Intents.ACTION_STOP_NEARBY
                putExtra(KyrnConstants.Intents.EXTRA_INTERNAL_TOKEN, INTERNAL_INTENT_TOKEN)
            }
            val stopPending = PendingIntent.getBroadcast(
                app,
                SYNC_NOTIFICATION_ID + 1,
                stopIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val title = if (pausedReason != null) "Nearby paused" else "Nearby active"
            val body = pausedReason ?: "Bluetooth nearby sync is running"
            val publicSyncNotification = NotificationCompat.Builder(app, SYNC_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(PUBLIC_TITLE)
                .setContentText(if (pausedReason != null) "Paused" else "Active")
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .build()
            return NotificationCompat.Builder(app, SYNC_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(title)
                .setContentText(body)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setPublicVersion(publicSyncNotification)
                .setContentIntent(openPending)
                .addAction(0, "Stop Nearby", stopPending)
                .build()
        }

        fun updateOngoingSyncNotification(context: Context, pausedReason: String? = null) {
            val app = context.applicationContext ?: context
            val manager = app.getSystemService(Context.NOTIFICATION_SERVICE) as? AndroidNotificationManager ?: return
            runCatching {
                manager.notify(SYNC_NOTIFICATION_ID, buildOngoingSyncNotification(app, pausedReason))
            }
        }

        fun acknowledgeConversation(context: Context, conversationID: String) {
            val safe = sanitizePeerId(conversationID) ?: return
            val canonical = ContactStore.canonicalConversationId(safe)
            val instances = synchronized(liveInstances) { liveInstances.toList() }
            if (instances.isEmpty()) {
                runCatching {
                    NotificationManagerCompat.from(context.applicationContext)
                        .cancel(dmNotificationId(canonical))
                }
            } else {
                instances.forEach { it.clearForConversation(canonical) }
            }
        }

        fun clearAllForAccountReset(context: Context) {
            internalIntentTokenRef.set(generateInternalToken())
            val app = context.applicationContext ?: context
            val instances = synchronized(liveInstances) { liveInstances.toList() }
            if (instances.isEmpty()) {
                runCatching { NotificationManagerCompat.from(app).cancelAll() }
            } else {
                instances.forEach { it.clearAll() }
            }
        }

        internal fun dmNotificationId(canonicalId: String): Int =
            DM_ID_OFFSET + ((canonicalId.hashCode() and 0x7FFF_FFFF) % ID_RANGE)

        internal fun verificationNotificationId(peerID: String?): Int {
            val key = peerID ?: "verification"
            return VERIFY_ID_OFFSET + ((key.hashCode() and 0x7FFF_FFFF) % ID_RANGE)
        }

        private fun canPostNotifications(context: Context): Boolean {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val granted = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS
                ) == PackageManager.PERMISSION_GRANTED
                if (!granted) return false
            }
            return runCatching { NotificationManagerCompat.from(context).areNotificationsEnabled() }
                .getOrDefault(true)
        }

        private fun buildOpenChatPendingIntent(context: Context, peerID: String): PendingIntent {
            val intent = Intent(context, KyrnActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(KyrnConstants.Intents.EXTRA_INTERNAL_TOKEN, INTERNAL_INTENT_TOKEN)
                putExtra(KyrnConstants.Intents.EXTRA_OPEN_PRIVATE_CHAT, true)
                putExtra(KyrnConstants.Intents.EXTRA_PEER_ID, peerID)
            }
            return PendingIntent.getActivity(
                context,
                dmNotificationId(peerID),
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        }

        private fun buildMarkReadPendingIntent(context: Context, peerID: String): PendingIntent {
            val intent = Intent(context, NotifActionReceiver::class.java).apply {
                action = KyrnConstants.Intents.ACTION_MARK_READ
                putExtra(KyrnConstants.Intents.EXTRA_INTERNAL_TOKEN, INTERNAL_INTENT_TOKEN)
                putExtra(KyrnConstants.Intents.EXTRA_PEER_ID, peerID)
            }
            return PendingIntent.getBroadcast(
                context,
                dmNotificationId(peerID) + 1,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        }
    }
}
