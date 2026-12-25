package app.kyrn.nostr

import org.bouncycastle.crypto.params.MLKEMPublicKeyParameters

sealed class WrapKey {
    object Classic : WrapKey()

    class Pq(val ek: MLKEMPublicKeyParameters) : WrapKey()
}

class PqKeyUnusableException : Exception("pinned key unusable")

fun interface WrapKeySource {
    fun keyFor(recipientHex: String): WrapKey
}
