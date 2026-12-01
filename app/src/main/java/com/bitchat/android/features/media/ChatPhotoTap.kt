package com.bitchat.android.features.media

/** Active full-screen photo viewer state for a single chat conversation. */
data class ChatPhotoViewerState(
    val chatPubkey: String,
    val accountPubkey: String,
    val pictures: List<String>,
    val initialPage: Int
)

/**
 * Pure tap and state-transition rules for opening chat photos full screen.
 * Ensures Requests, unloaded or placeholder photos, and cross-chat/account transitions
 * never open or retain a viewer.
 */
object ChatPhotoTap {
    /**
     * Resolves whether tapping photo [tappedIndex] of [pictures] in a chat should open the viewer.
     * Returns `null` if the chat is a Request, the photo has not finished loading, [pictures] is
     * empty, [tappedIndex] is out of bounds, or the tapped entry is blank.
     */
    fun resolveViewerOnTap(
        chatPubkey: String,
        accountPubkey: String = "",
        isRequest: Boolean,
        isLoaded: Boolean,
        pictures: List<String>,
        tappedIndex: Int
    ): ChatPhotoViewerState? {
        if (isRequest || !isLoaded) return null
        if (pictures.isEmpty() || tappedIndex !in pictures.indices) return null
        if (pictures[tappedIndex].isBlank()) return null
        return ChatPhotoViewerState(
            chatPubkey = chatPubkey,
            accountPubkey = accountPubkey,
            pictures = pictures,
            initialPage = tappedIndex
        )
    }

    /**
     * Reconciles an open [current] viewer state against updated chat/account state.
     * Clears the viewer if the chat became a Request, or if the chat pubkey or account changed.
     */
    fun reconcileViewerState(
        current: ChatPhotoViewerState?,
        chatPubkey: String,
        accountPubkey: String = "",
        isRequest: Boolean
    ): ChatPhotoViewerState? {
        if (current == null || isRequest) return null
        if (current.chatPubkey != chatPubkey || current.accountPubkey != accountPubkey) return null
        return current
    }
}
