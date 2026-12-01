package com.bitchat.android.circles

/**
 * A private end-to-end encrypted Circle of 3 to 15 fixed participants (self + 2..14 others).
 * Identified deterministically by [circleId] = SHA-256 of sorted distinct lowercase 64-hex member pubkeys joined by ",".
 */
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
    /** Other participants besides the active account owner. */
    fun otherMembers(): List<String> =
        members.filterNot { it.equals(ownerPubkey, ignoreCase = true) }
}

/**
 * One decrypted NIP-17 kind-14 post or threaded reply inside a [Circle].
 */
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

/**
 * Validated result of parsing an incoming NIP-17 kind-14 multi-recipient rumor.
 */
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
