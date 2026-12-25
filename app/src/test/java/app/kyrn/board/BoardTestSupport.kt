package app.kyrn.board

import app.kyrn.nostr.NostrEvent
import app.kyrn.nostr.NostrKeyCrypto
import app.kyrn.nostr.NostrKind

internal const val DAY_MS = 24L * 60L * 60L * 1000L

internal class TestNostrAuthor {
    private val keyPair = NostrKeyCrypto.generateKeyPair()
    val privHex: String = keyPair.first
    val pubHex: String = keyPair.second

    fun signBoardNote(text: String, createdAtSec: Int): NostrEvent = NostrEvent(
        pubkey = pubHex,
        createdAt = createdAtSec,
        kind = NostrKind.TEXT_NOTE,
        tags = listOf(listOf("t", "kyrn-board")),
        content = text
    ).sign(privHex)

    fun signDeletion(targetEventId: String, createdAtSec: Int): NostrEvent = NostrEvent(
        pubkey = pubHex,
        createdAt = createdAtSec,
        kind = NostrKind.DELETION,
        tags = listOf(listOf("e", targetEventId), listOf("t", "kyrn-board")),
        content = ""
    ).sign(privHex)
}
