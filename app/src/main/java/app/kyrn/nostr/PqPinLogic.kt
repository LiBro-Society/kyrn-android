package app.kyrn.nostr

class PqPin(
    val contactPubkey: String,
    val keySha256: String,
    val publicKey: ByteArray,
    val keyCreatedAt: Long,
    val keyEventId: String,
    val firstSeenMs: Long,
    val lastChangedMs: Long
) {
    override fun equals(other: Any?): Boolean =
        other is PqPin && other.contactPubkey == contactPubkey && other.keySha256 == keySha256 &&
            other.publicKey.contentEquals(publicKey) && other.keyCreatedAt == keyCreatedAt &&
            other.keyEventId == keyEventId && other.firstSeenMs == firstSeenMs && other.lastChangedMs == lastChangedMs

    override fun hashCode(): Int = contactPubkey.hashCode() * 31 + keySha256.hashCode()
}

object PqPinLogic {
    sealed class Decision {
        object Ignore : Decision()

        data class First(val pin: PqPin) : Decision()

        data class Refresh(val pin: PqPin) : Decision()

        data class Change(val pin: PqPin) : Decision()
    }

    fun decide(current: PqPin?, contactPubkey: String, found: PqPrekey.Result.Accepted, nowMs: Long): Decision {
        if (found.publicKey.size != PqKeys.PUBLIC_KEY_BYTES) return Decision.Ignore
        val hash = PqPrekeyLogic.keySha256(found.publicKey)
        if (current == null) {
            return Decision.First(
                PqPin(contactPubkey, hash, found.publicKey.copyOf(), found.createdAt, found.eventId, nowMs, nowMs)
            )
        }
        val currentEvent = PqPrekey.Result.Accepted(current.publicKey, current.keyCreatedAt, current.keyEventId)
        if (!PqPrekey.isNewer(currentEvent, found)) return Decision.Ignore
        val sameKey = hash == current.keySha256 && found.publicKey.contentEquals(current.publicKey)
        return if (sameKey) {
            Decision.Refresh(
                PqPin(
                    contactPubkey, hash, current.publicKey.copyOf(), found.createdAt, found.eventId,
                    current.firstSeenMs, current.lastChangedMs
                )
            )
        } else {
            Decision.Change(
                PqPin(
                    contactPubkey, hash, found.publicKey.copyOf(), found.createdAt, found.eventId,
                    current.firstSeenMs, nowMs
                )
            )
        }
    }
}
