package app.kyrn.shell

import app.kyrn.feed.ProfileData
import app.kyrn.nostr.DmRecipientKind

internal object DmGating {
    fun canMessage(profile: ProfileData?): Boolean = profile == null || !TipAssetLogic.isBridged(profile)

    fun chatPayAllowed(kind: DmRecipientKind?, profile: ProfileData?): Boolean {
        if (!canMessage(profile)) return false
        return when (kind) {
            DmRecipientKind.APP_PQ, DmRecipientKind.APP_CLASSIC -> true
            DmRecipientKind.UNKNOWN ->
                TipAssetLogic.eligibleKaspaAddress(profile) != null || TipAssetLogic.eligibleBaseAddress(profile) != null
            DmRecipientKind.NIP17, null -> false
        }
    }
}
