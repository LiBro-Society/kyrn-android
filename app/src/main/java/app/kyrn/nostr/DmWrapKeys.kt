package app.kyrn.nostr

import android.content.Context

object DmWrapKeys {
    private val HEX64 = Regex("^[0-9a-f]{64}$")

    fun forSender(context: Context, senderPubkeyHex: String): WrapKeySource {
        val app = context.applicationContext
        val own = norm(senderPubkeyHex)
        return WrapKeySource { recipient ->
            keyForLookup(
                own = own,
                recipientHex = recipient,
                lookup = { o, c -> PqPins.lookup(app, o, c) },
                relayHeld = { o -> PqOwnPrekeys.lookupRelayHeld(app, o) },
                ownRequiresPq = { o -> PqOwnPrekeys.ownRequiresPqOrError(app, o) },
                ownDerivedKey = { o ->
                    if (PqOwnPrekeys.isOwnedElsewhere(app, o)) null
                    else PqAccountKey.ownPublicKey(app, expectedPubkeyHex = o)
                }
            )
        }
    }

    internal fun keyFor(
        own: String?,
        recipientHex: String,
        lookup: (own: String, contact: String) -> PqPins.PinLookup,
        relayHeld: (own: String) -> ByteArray?,
        ownRequiresPq: (own: String) -> Boolean = { false },
        ownDerivedKey: (own: String) -> ByteArray? = { null }
    ): WrapKey = keyForLookup(
        own = own,
        recipientHex = recipientHex,
        lookup = lookup,
        relayHeld = { o -> relayHeld(o)?.let { PqOwnPrekeys.RelayHeldLookup.Found(it) } ?: PqOwnPrekeys.RelayHeldLookup.Absent },
        ownRequiresPq = { o -> ownRequiresPq(o) },
        ownDerivedKey = ownDerivedKey
    )

    internal fun keyForLookup(
        own: String?,
        recipientHex: String,
        lookup: (own: String, contact: String) -> PqPins.PinLookup,
        relayHeld: (own: String) -> PqOwnPrekeys.RelayHeldLookup,
        ownRequiresPq: (own: String) -> Boolean?,
        ownDerivedKey: (own: String) -> ByteArray?
    ): WrapKey {
        if (own == null) throw PqKeyUnusableException()
        val recipient = norm(recipientHex) ?: throw PqKeyUnusableException()
        if (recipient == own) {
            when (val held = relayHeld(own)) {
                is PqOwnPrekeys.RelayHeldLookup.Found -> {
                    return PqKeys.parsePublicKey(held.key)?.let { WrapKey.Pq(it) } ?: throw PqKeyUnusableException()
                }
                PqOwnPrekeys.RelayHeldLookup.Error -> throw PqKeyUnusableException()
                PqOwnPrekeys.RelayHeldLookup.Absent -> Unit
            }
            val requiresPq = ownRequiresPq(own) ?: throw PqKeyUnusableException()
            if (requiresPq) {
                val derived = ownDerivedKey(own) ?: throw PqKeyUnusableException()
                return PqKeys.parsePublicKey(derived)?.let { WrapKey.Pq(it) } ?: throw PqKeyUnusableException()
            }
            return WrapKey.Classic
        }
        return when (val found = lookup(own, recipient)) {
            PqPins.PinLookup.NotPinned -> WrapKey.Classic
            PqPins.PinLookup.Error -> throw PqKeyUnusableException()
            is PqPins.PinLookup.Pinned -> usable(found.pin) ?: throw PqKeyUnusableException()
        }
    }

    private fun usable(pin: PqPin): WrapKey.Pq? {
        if (PqPrekeyLogic.keySha256(pin.publicKey) != pin.keySha256) return null
        return PqKeys.parsePublicKey(pin.publicKey)?.let { WrapKey.Pq(it) }
    }

    private fun norm(pubkey: String): String? = pubkey.trim().lowercase().takeIf { HEX64.matches(it) }
}
