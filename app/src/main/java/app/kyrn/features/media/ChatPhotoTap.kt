package app.kyrn.features.media

data class ChatPhotoViewerState(
    val chatPubkey: String,
    val accountPubkey: String,
    val pictures: List<String>,
    val initialPage: Int
)

object ChatPhotoTap {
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
        val tappedUrl = pictures[tappedIndex]
        if (tappedUrl.isBlank()) return null
        val validPictures = pictures.filter { it.isNotBlank() }
        val mappedIndex = pictures.subList(0, tappedIndex).count { it.isNotBlank() }
        if (validPictures.isEmpty() || mappedIndex !in validPictures.indices) return null
        return ChatPhotoViewerState(
            chatPubkey = chatPubkey,
            accountPubkey = accountPubkey,
            pictures = validPictures,
            initialPage = mappedIndex
        )
    }

    fun reconcileViewerState(
        current: ChatPhotoViewerState?,
        chatPubkey: String,
        accountPubkey: String = "",
        isRequest: Boolean,
        activePictures: Set<String>? = null
    ): ChatPhotoViewerState? {
        if (current == null || isRequest) return null
        if (current.chatPubkey != chatPubkey || current.accountPubkey != accountPubkey) return null
        if (activePictures != null && current.pictures.none { it in activePictures }) return null
        return current
    }
}
