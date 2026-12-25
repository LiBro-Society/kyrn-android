package app.kyrn.testhook

import app.kyrn.model.ChatMessage

internal class ArrivedMessageMatcher(
    alreadyPresent: Iterable<ChatMessage>,
    private val accepts: (ChatMessage) -> Boolean
) {
    private val seenIDs: Set<String> = alreadyPresent.mapTo(HashSet()) { it.id }

    fun firstArrived(messages: Iterable<ChatMessage>): ChatMessage? =
        messages.firstOrNull { it.id !in seenIDs && accepts(it) }
}
