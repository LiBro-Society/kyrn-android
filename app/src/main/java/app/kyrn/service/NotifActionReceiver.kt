package app.kyrn.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import app.kyrn.services.ChatStateHub
import app.kyrn.services.ContactStore
import app.kyrn.util.KyrnConstants
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

class NotifActionReceiver : BroadcastReceiver() {
    sealed class ParsedAction {
        data class MarkRead(val peerId: String) : ParsedAction()
        data object StopNearby : ParsedAction()
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val parsed = parseAction(intent) ?: return
        val appContext = context.applicationContext ?: context
        when (parsed) {
            is ParsedAction.StopNearby -> {
                val stopEpoch = SyncForegroundService.markUserStoppedAndCaptureEpoch()
                runCatching { PermissionController.publishRadioState(appContext, bleRequired = true) }
                val pending = goAsync()
                val handler = CoroutineExceptionHandler { _, _ -> }
                CoroutineScope(SupervisorJob() + Dispatchers.IO + handler).launch {
                    try {
                        withTimeout(RECEIVER_TIMEOUT_MS) {
                            SyncForegroundService.stopIfEpochMatches(appContext, stopEpoch, byUser = true)
                        }
                    } finally {
                        runCatching { pending.finish() }
                    }
                }
            }
            is ParsedAction.MarkRead -> {
                val pending = goAsync()
                val handler = CoroutineExceptionHandler { _, _ -> }
                CoroutineScope(SupervisorJob() + Dispatchers.IO + handler).launch {
                    try {
                        withTimeout(RECEIVER_TIMEOUT_MS) {
                            val canonical = ContactStore.canonicalConversationId(parsed.peerId)
                            ChatStateHub.setPrivateConversationRead(canonical, true)
                            ChatStateHub.awaitConversationPersistenceSuspend()
                            KyrnNotifier.acknowledgeConversation(appContext, canonical)
                        }
                    } finally {
                        runCatching { pending.finish() }
                    }
                }
            }
        }
    }

    companion object {
        private const val RECEIVER_TIMEOUT_MS = 5_000L

        internal fun parseAction(
            intent: Intent?,
            expectedToken: String = KyrnNotifier.INTERNAL_INTENT_TOKEN
        ): ParsedAction? {
            if (intent == null) return null
            val action = runCatching { intent.action }.getOrNull() ?: return null
            val token = runCatching {
                intent.getStringExtra(KyrnConstants.Intents.EXTRA_INTERNAL_TOKEN)
            }.getOrNull()
            if (!KyrnNotifier.isValidInternalToken(token, expectedToken)) return null

            return when (action) {
                KyrnConstants.Intents.ACTION_STOP_NEARBY -> ParsedAction.StopNearby
                KyrnConstants.Intents.ACTION_MARK_READ -> {
                    val rawPeer = runCatching {
                        intent.getStringExtra(KyrnConstants.Intents.EXTRA_PEER_ID)
                    }.getOrNull()
                    val safePeer = KyrnNotifier.sanitizePeerId(rawPeer) ?: return null
                    ParsedAction.MarkRead(safePeer)
                }
                else -> null
            }
        }
    }
}
