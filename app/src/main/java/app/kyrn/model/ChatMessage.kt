package app.kyrn.model

import android.os.Parcelable
import kotlinx.parcelize.Parcelize
import java.util.Date
import java.util.UUID

@Parcelize
enum class ChatMessageType : Parcelable {
    Text,
    Image,
    Payment;

    companion object {
        fun fromStored(raw: String?): ChatMessageType = when (raw?.trim()) {
            "Image" -> Image
            "Payment" -> Payment
            "Text", "Message", null, "" -> Text
            else -> Text
        }
    }
}

sealed class DeliveryStatus : Parcelable {
    @Parcelize
    data object Sending : DeliveryStatus()

    @Parcelize
    data object Sent : DeliveryStatus()

    @Parcelize
    data class Delivered(val to: String, val at: Date) : DeliveryStatus()

    @Parcelize
    data class Read(val by: String, val at: Date) : DeliveryStatus()

    @Parcelize
    data class Failed(val reason: String) : DeliveryStatus()

    @Parcelize
    data class PartiallyDelivered(val reached: Int, val total: Int) : DeliveryStatus()

    fun getDisplayText(): String = when (this) {
        is Sending -> "Sending..."
        is Sent -> "Sent"
        is Delivered -> "Delivered to $to"
        is Read -> "Read by $by"
        is Failed -> "Failed: $reason"
        is PartiallyDelivered -> "Delivered to $reached/$total"
    }
}

/**
 * Clean-room immutable chat message model (pure MPL-2.0).
 * Local storage model only; Layer B uses its own binary envelope framing.
 */
@Parcelize
data class ChatMessage(
    val id: String = UUID.randomUUID().toString().uppercase(),
    val sender: String,
    val content: String,
    val type: ChatMessageType = ChatMessageType.Text,
    val timestamp: Date,
    val isRelay: Boolean = false,
    val isPrivate: Boolean = true,
    val recipientNickname: String? = null,
    val senderPeerID: String? = null,
    val mentions: List<String>? = null,
    val channel: String? = null,
    val deliveryStatus: DeliveryStatus? = null,
    val senderNostrPubkey: String? = null,
    val isForwardSecret: Boolean = true
) : Parcelable {
    fun isFromSelf(currentUserNickname: String, myPeerId: String): Boolean {
        val peer = senderPeerID?.trim()
        if (!peer.isNullOrEmpty() && myPeerId.isNotEmpty()) {
            return peer.equals(myPeerId.trim(), ignoreCase = true)
        }
        val nostrPub = senderNostrPubkey?.trim()
        if (!nostrPub.isNullOrEmpty()) {
            return myPeerId.isNotEmpty() && nostrPub.take(16).equals(myPeerId.trim(), ignoreCase = true)
        }
        if (currentUserNickname.isNotEmpty() &&
            (sender == currentUserNickname || sender.startsWith("$currentUserNickname#"))
        ) {
            return true
        }
        return false
    }
}
