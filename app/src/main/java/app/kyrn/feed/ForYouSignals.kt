package app.kyrn.feed

data class SignalCounts(
    val likes: Int = 0,
    val replies: Int = 0,
    val reposts: Int = 0,
    val tips: Int = 0,
    val opens: Int = 0,
    val scrollPasts: Int = 0
)

enum class LocalSignalKind { LIKE, REPLY, REPOST, TIP, OPEN, SCROLL_PAST }

data class PersonalSignals(
    val authorSignals: Map<String, SignalCounts> = emptyMap(),
    val topicSignals: Map<String, SignalCounts> = emptyMap(),
    val followedTopics: Set<String> = emptySet(),
    val showLessAuthors: Set<String> = emptySet(),
    val showLessTopics: Set<String> = emptySet(),
    val mutedAuthors: Set<String> = emptySet(),
    val preferredLanguage: String? = null
) {
    fun isEmpty(): Boolean =
        authorSignals.isEmpty() &&
            topicSignals.isEmpty() &&
            followedTopics.isEmpty() &&
            showLessAuthors.isEmpty() &&
            showLessTopics.isEmpty() &&
            mutedAuthors.isEmpty()

    companion object {
        val EMPTY = PersonalSignals()
    }
}
