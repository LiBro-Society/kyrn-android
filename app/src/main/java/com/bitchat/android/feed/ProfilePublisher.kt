package com.bitchat.android.feed

import android.content.Context
import com.bitchat.android.kaspa.KaspaPreferenceManager
import com.bitchat.android.kaspa.core.KaspaAddress
import com.bitchat.android.nostr.NostrEvent
import com.google.gson.JsonObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Builds, signs and sends the account's kind 0 profile. */
object ProfilePublisher {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** For a screen that closes right away: the publish keeps running after it is gone. */
    fun publishDetached(context: Context, base: JsonObject?, baseCreatedAt: Int, edits: ProfileEdits) {
        val app = context.applicationContext
        appScope.launch { publish(app, base, baseCreatedAt, edits) }
    }

    /**
     * Publishes the first kind 0 profile of a brand-new account created on this phone, automatically
     * including the in-app Kaspa wallet address so tips and chat payments work out of the box
     * (mesh sharing stays off by default). Guards against concurrent wipe/import/restore.
     */
    suspend fun publishFirstProfile(
        context: Context,
        name: String,
        expectedPubkeyHex: String? = null
    ): Result {
        val app = context.applicationContext
        val initial = FeedAccount.state.value
        val targetPub = expectedPubkeyHex?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            ?: initial.publicKeyHex?.lowercase()
            ?: return Result.NoAccount
        if (!initial.createdHere || !initial.publicKeyHex.equals(targetPub, ignoreCase = true)) {
            return Result.NoAccount
        }
        val addr = FeedAccount.walletAddress(app)
        val afterDerive = FeedAccount.state.value
        if (!afterDerive.createdHere || !afterDerive.publicKeyHex.equals(targetPub, ignoreCase = true)) {
            return Result.NoAccount
        }
        val result = publish(
            context = app,
            base = null,
            baseCreatedAt = 0,
            edits = ProfileEdits(name.trim(), "", ""),
            kaspaAddressOverride = addr,
            expectedPubkeyHex = targetPub
        )
        if (result is Result.Sent && addr != null) {
            val current = FeedAccount.state.value
            if (current.createdHere &&
                current.publicKeyHex.equals(targetPub, ignoreCase = true) &&
                FeedAccount.walletAddress(app).equals(addr, ignoreCase = true)
            ) {
                KaspaPreferenceManager.saveAddress(app, addr)
                FeedAccount.setKaspaInProfile(app, true)
            }
        }
        return result
    }

    /** Detached version of [publishFirstProfile] for the Welcome sheet, which closes immediately. */
    fun publishFirstProfileDetached(context: Context, name: String, expectedPubkeyHex: String? = null) {
        val app = context.applicationContext
        val capturedPub = expectedPubkeyHex?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            ?: FeedAccount.state.value.publicKeyHex?.lowercase()
        appScope.launch { publishFirstProfile(app, name, capturedPub) }
    }

    sealed class Result {
        object NoAccount : Result()
        data class Failed(val reason: String) : Result()
        /** [confirmed] = the event came back from a relay. False means sent but not seen yet. */
        data class Sent(val confirmed: Boolean) : Result()
    }

    sealed class KaspaPublishResult {
        data class Added(val confirmed: Boolean) : KaspaPublishResult()
        data class LoadFailed(val message: String) : KaspaPublishResult()
        data class Failed(val message: String) : KaspaPublishResult()
        object NoAccount : KaspaPublishResult()
        object InvalidAddress : KaspaPublishResult()
    }

    /**
     * Loads the newest existing profile first (respecting so imported profiles never erase
     * existing fields), saves [inAppAddress] into profile prefs, and publishes an updated kind 0
     * with `kaspa_address` set. If [OwnProfile.load] fails or cannot confirm profile state for an
     * imported account, publishes nothing and returns [KaspaPublishResult.LoadFailed].
     */
    suspend fun publishKaspaAddress(
        context: Context,
        inAppAddress: String,
        editsOverride: ProfileEdits? = null
    ): KaspaPublishResult = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val validAddr = inAppAddress.trim().lowercase().takeIf { KaspaAddress.isValid(it) }
            ?: return@withContext KaspaPublishResult.InvalidAddress
        val account = FeedAccount.state.value
        val pub = account.publicKeyHex?.lowercase() ?: return@withContext KaspaPublishResult.NoAccount

        val loaded = OwnProfile.load(app, pub, account.createdHere)
        if (loaded.status != OwnProfileLoad.Status.READY) {
            val msg = if (loaded.status == OwnProfileLoad.Status.NOT_FOUND) {
                "No profile found yet. Save your profile first, then try again."
            } else {
                "Couldn't load your profile. Try again."
            }
            return@withContext KaspaPublishResult.LoadFailed(msg)
        }

        // Re-verify active account and wallet identity after suspending on OwnProfile.load.
        if (!FeedAccount.state.value.publicKeyHex.equals(pub, ignoreCase = true) ||
            !FeedAccount.walletAddress(app).equals(validAddr, ignoreCase = true)
        ) {
            return@withContext KaspaPublishResult.NoAccount
        }

        val p = loaded.profile
        val edits = editsOverride ?: ProfileEdits(
            name = p?.name ?: "",
            about = p?.about ?: "",
            picture = p?.picture ?: ""
        )

        when (
            val r = publish(
                context = app,
                base = p?.raw,
                baseCreatedAt = loaded.createdAt,
                edits = edits,
                kaspaAddressOverride = validAddr,
                expectedPubkeyHex = pub
            )
        ) {
            is Result.Sent -> {
                if (FeedAccount.state.value.publicKeyHex.equals(pub, ignoreCase = true) &&
                    FeedAccount.walletAddress(app).equals(validAddr, ignoreCase = true)
                ) {
                    KaspaPreferenceManager.saveAddress(app, validAddr)
                    FeedAccount.setKaspaInProfile(app, true)
                }
                KaspaPublishResult.Added(r.confirmed)
            }
            is Result.Failed -> KaspaPublishResult.Failed(r.reason)
            Result.NoAccount -> KaspaPublishResult.NoAccount
        }
    }

    /**
     * [base] is the profile as it currently exists (fetched for an imported key, our own last
     * published one for a key made here); every field not in [edits] is kept. Never call this for an
     * imported account without a successful fetch (or the user's explicit "publish a new one").
     *
     * When [kaspaAddressOverride] is null (ordinary profile edits), any valid `kaspa_address` already
     * on [base] is preserved unchanged instead of consulting stale local preferences.
     */
    suspend fun publish(
        context: Context,
        base: JsonObject?,
        baseCreatedAt: Int,
        edits: ProfileEdits,
        kaspaAddressOverride: String? = null,
        expectedPubkeyHex: String? = null
    ): Result {
        val account = FeedAccount.state.value
        val pub = account.publicKeyHex?.lowercase() ?: return Result.NoAccount
        if (expectedPubkeyHex != null && !pub.equals(expectedPubkeyHex.trim(), ignoreCase = true)) {
            return Result.NoAccount
        }
        val priv = FeedAccount.privateKeyHex(context) ?: return Result.Failed("The key could not be read from storage.")
        val existingKaspa = base?.get(ProfileMetadata.KASPA_FIELD)
            ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
            ?.asString
            ?.trim()
            ?.lowercase()
            ?.takeIf { KaspaAddress.isValid(it) }
        val kaspa = kaspaAddressOverride?.trim()?.lowercase()?.takeIf { KaspaAddress.isValid(it) }
            ?: existingKaspa
        val content = ProfileMetadata.buildContent(base, edits, kaspa)
        val now = (System.currentTimeMillis() / 1000).toInt()
        // Strictly newer than what exists, or relays would keep the old version.
        val createdAt = maxOf(now, maxOf(baseCreatedAt, FeedAccount.ownProfileCreatedAt(context)) + 1)
        val event: NostrEvent = try {
            NostrEvent.createMetadata(content, pub, priv, createdAt)
        } catch (e: Exception) {
            return Result.Failed("Signing failed.")
        }
        // Never send something that would not verify for readers.
        if (!ProfileVerifier.isAcceptable(event, pub)) return Result.Failed("The signed profile did not verify.")
        if (!FeedAccount.state.value.publicKeyHex.equals(pub, ignoreCase = true)) {
            return Result.NoAccount
        }
        FeedAccount.saveOwnProfile(context, content, createdAt)
        try { FeedDatabase.getInstance(context).putProfileIfNewer(event) } catch (_: Exception) { }
        FeedNetwork.recordLocalProfile(event)
        FeedNetwork.publish(context, event, baseCreatedAt = baseCreatedAt)
        val seen = FeedNetwork.confirmSeen(context, pub, event.id)
        return Result.Sent(seen)
    }
}
