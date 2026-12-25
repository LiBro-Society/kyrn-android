package app.kyrn.nostr

import app.kyrn.model.DeliveryStatus
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

object DmSendFailures {
    const val MAX_TRACKED = 256

    const val REASON = "Recipient message key unusable"

    private val lock = Any()
    private val failedIds = LinkedHashSet<String>()
    private val _failed = MutableSharedFlow<String>(extraBufferCapacity = 64)

    val failed: SharedFlow<String> = _failed.asSharedFlow()

    fun status(): DeliveryStatus = DeliveryStatus.Failed(REASON)

    fun record(messageID: String) {
        if (messageID.isEmpty()) return
        synchronized(lock) {
            failedIds.remove(messageID)
            failedIds.add(messageID)
            while (failedIds.size > MAX_TRACKED) {
                val oldest = failedIds.iterator()
                oldest.next()
                oldest.remove()
            }
        }
        _failed.tryEmit(messageID)
    }

    fun hasFailed(messageID: String): Boolean = synchronized(lock) { messageID in failedIds }

    fun clear(messageID: String) {
        synchronized(lock) { failedIds.remove(messageID) }
    }

    fun clearAll() {
        synchronized(lock) { failedIds.clear() }
    }

    fun applySent(messageID: String, update: (DeliveryStatus) -> Unit) {
        if (hasFailed(messageID)) update(status()) else update(DeliveryStatus.Sent)
    }

    internal fun sizeForTests(): Int = synchronized(lock) { failedIds.size }
}
