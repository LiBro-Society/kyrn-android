package app.kyrn.circles

data class Circle(
    val circleId: String,
    val ownerPubkey: String,
    val name: String,
    val members: List<String>,
    val creatorPubkey: String,
    val accepted: Boolean,
    val muted: Boolean = false,
    val unreadCount: Int = 0,
    val createdAt: Int,
    val lastActivityAt: Int,
    val lastMessagePreview: String? = null
) {
    fun otherMembers(): List<String> =
        members.filterNot { it.equals(ownerPubkey, ignoreCase = true) }
}

data class CircleMessage(
    val id: String,
    val circleId: String,
    val ownerPubkey: String,
    val senderPubkey: String,
    val content: String,
    val createdAt: Int,
    val replyToId: String? = null,
    val pendingDelivery: Boolean = false
) {
    val isReply: Boolean get() = !replyToId.isNullOrBlank()
    val isOwn: Boolean get() = senderPubkey.equals(ownerPubkey, ignoreCase = true)
}

data class ParsedCircleRumor(
    val rumorId: String,
    val circleId: String,
    val senderPubkey: String,
    val members: List<String>,
    val subject: String?,
    val content: String,
    val replyToId: String?,
    val createdAt: Int
)
