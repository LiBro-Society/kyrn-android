package app.kyrn.nostr

object RumorContent {
    const val MAX_TEXT_CHARS = 65_535

    enum class Kind { PLAIN_TEXT, ATTACHMENT, DROP }

    fun classify(rumorKind: Int, content: String?): Kind = when {
        rumorKind == NostrKind.FILE_MESSAGE -> Kind.ATTACHMENT
        rumorKind != NostrKind.DIRECT_MESSAGE || content == null -> Kind.DROP
        content.isBlank() || content.length > MAX_TEXT_CHARS -> Kind.DROP
        else -> Kind.PLAIN_TEXT
    }

    fun messageId(rumor: NostrEvent): String = rumor.computeEventIdHex()
}
