package com.bitchat.android.model

data class BoundNostrAccount(
    val nostrPubkeyBytes: ByteArray,
    val schnorrProofBytes: ByteArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false
        other as BoundNostrAccount
        return nostrPubkeyBytes.contentEquals(other.nostrPubkeyBytes) &&
            schnorrProofBytes.contentEquals(other.schnorrProofBytes)
    }

    override fun hashCode(): Int {
        var result = nostrPubkeyBytes.contentHashCode()
        result = 31 * result + schnorrProofBytes.contentHashCode()
        return result
    }
}

/**
 * Process-wide holder for the local device's TLV 0xE2/0xE3 Nostr binding proof
 * and verifier callback, placed in `model` so shared mesh/model sources compile in `:wear`.
 */
object LocalAccountBinding {
    @Volatile
    var value: BoundNostrAccount? = null

    @Volatile
    var verifier: ((
        peerIdHex: String,
        noisePublicKey: ByteArray,
        signingPublicKey: ByteArray,
        nostrPubkeyBytes: ByteArray?,
        schnorrProofBytes: ByteArray?
    ) -> String?)? = null
}

/**
 * Process-wide gateway capability toggle mirror in `model` so shared mesh/model sources compile in
 * `:wear` (where gateway mode remains off) while the phone app enables and updates it live.
 */
object LocalGatewayState {
    @Volatile
    var enabled: Boolean = false

    /** Optional live connectivity hook installed by the phone app; null defaults to online for tests/wear. */
    @Volatile
    var isOnlineProvider: (() -> Boolean)? = null

    fun isAdvertisingGateway(): Boolean =
        enabled && (isOnlineProvider?.invoke() ?: true)
}
