package com.bitchat.android.courier

import com.bitchat.android.nostr.Bech32

/**
 * Trust-tier gate deciding whether this device will carry courier mail for a connected peer:
 * - Mutual bitchat favorites and mutual Nostr follows receive the higher [CourierDepositTier.FAVORITE]
 *   quota (`5` envelopes, protected from verified-tier eviction).
 * - Other direct verified nearby peers (`isVerifiedNearby`) receive [CourierDepositTier.VERIFIED]
 *   (`2` envelopes, shared pool capped at `20`).
 * - Everyone else is rejected (`null`).
 */
object CourierDepositPolicy {
    fun classifyTier(
        depositorNoiseKey: ByteArray,
        boundNostrPubkeyHex: String?,
        favoriteNostrPubkeyBech32: String?,
        isVerifiedNearby: Boolean,
        isMutualFavorite: (ByteArray) -> Boolean,
        isMutualNostrFollow: (String) -> Boolean
    ): CourierDepositTier? {
        if (isMutualFavorite(depositorNoiseKey)) {
            return CourierDepositTier.FAVORITE
        }
        val nostrHex = normalizePubkeyHex(boundNostrPubkeyHex)
            ?: npubToHex(favoriteNostrPubkeyBech32)
        if (nostrHex != null && isMutualNostrFollow(nostrHex)) {
            return CourierDepositTier.FAVORITE
        }
        return if (isVerifiedNearby) CourierDepositTier.VERIFIED else null
    }

    internal fun normalizePubkeyHex(raw: String?): String? {
        val clean = raw?.trim()?.lowercase() ?: return null
        if (clean.length != 64 || !clean.all { it in '0'..'9' || it in 'a'..'f' }) return null
        return clean
    }

    internal fun npubToHex(npub: String?): String? {
        val raw = npub?.trim() ?: return null
        if (!raw.startsWith("npub1", ignoreCase = true)) {
            return normalizePubkeyHex(raw)
        }
        return runCatching {
            val (hrp, data) = Bech32.decode(raw)
            if (hrp != "npub" || data.size != 32) return null
            data.joinToString("") { "%02x".format(it) }
        }.getOrNull()
    }
}
