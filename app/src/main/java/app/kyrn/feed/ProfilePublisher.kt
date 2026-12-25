package app.kyrn.feed

import android.content.Context
import app.kyrn.base.BaseWalletRuntime
import app.kyrn.kaspa.KaspaPreferenceManager
import app.kyrn.kaspa.core.KaspaAddress
import app.kyrn.nostr.NostrEvent
import com.google.gson.JsonObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

object ProfilePublisher {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun publishDetached(context: Context, base: JsonObject?, baseCreatedAt: Int, edits: ProfileEdits) {
        val app = context.applicationContext
        appScope.launch { publish(app, base, baseCreatedAt, edits) }
    }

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
        val walletAddr = FeedAccount.walletAddress(app)
        val baseAddr = ProfileMetadata.parseValidBaseAddress(BaseWalletRuntime.baseAddress(app))
        val addr = walletAddr?.takeIf { baseAddr != null }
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
            expectedPubkeyHex = targetPub,
            baseAddressOverride = baseAddr.takeIf { addr != null }
        )
        if (result is Result.Sent && addr != null) {
            val current = FeedAccount.state.value
            if (current.createdHere &&
                current.publicKeyHex.equals(targetPub, ignoreCase = true) &&
                FeedAccount.walletAddress(app).equals(addr, ignoreCase = true) &&
                ProfileMetadata.parseValidBaseAddress(BaseWalletRuntime.baseAddress(app)) == baseAddr
            ) {
                KaspaPreferenceManager.saveAddress(app, addr)
                FeedAccount.setKaspaInProfile(app, true)
            }
        }
        return result
    }

    fun publishFirstProfileDetached(context: Context, name: String, expectedPubkeyHex: String? = null) {
        val app = context.applicationContext
        val capturedPub = expectedPubkeyHex?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            ?: FeedAccount.state.value.publicKeyHex?.lowercase()
        appScope.launch { publishFirstProfile(app, name, capturedPub) }
    }

    sealed class Result {
        object NoAccount : Result()
        data class Failed(val reason: String) : Result()
        data class Sent(val confirmed: Boolean) : Result()
    }

    sealed class KaspaPublishResult {
        data class Added(val confirmed: Boolean) : KaspaPublishResult()
        data class LoadFailed(val message: String) : KaspaPublishResult()
        data class Failed(val message: String) : KaspaPublishResult()
        object NoAccount : KaspaPublishResult()
        object InvalidAddress : KaspaPublishResult()
    }

    sealed class PaymentAddressesResult {
        data class Updated(val published: Boolean, val confirmed: Boolean) : PaymentAddressesResult()
        data class LoadFailed(val message: String) : PaymentAddressesResult()
        data class Failed(val message: String) : PaymentAddressesResult()
        object NoAccount : PaymentAddressesResult()
        object InvalidAddress : PaymentAddressesResult()
    }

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

        if (!FeedAccount.state.value.publicKeyHex.equals(pub, ignoreCase = true) ||
            !FeedAccount.walletAddress(app).equals(validAddr, ignoreCase = true)
        ) {
            return@withContext KaspaPublishResult.NoAccount
        }

        val validBaseAddr = ProfileMetadata.parseValidBaseAddress(BaseWalletRuntime.baseAddress(app))
            ?: return@withContext KaspaPublishResult.InvalidAddress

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
                expectedPubkeyHex = pub,
                baseAddressOverride = validBaseAddr
            )
        ) {
            is Result.Sent -> {
                if (FeedAccount.state.value.publicKeyHex.equals(pub, ignoreCase = true) &&
                    FeedAccount.walletAddress(app).equals(validAddr, ignoreCase = true) &&
                    ProfileMetadata.parseValidBaseAddress(BaseWalletRuntime.baseAddress(app)) == validBaseAddr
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

    suspend fun setPaymentAddressesOnProfile(
        context: Context,
        showOnProfile: Boolean,
        editsOverride: ProfileEdits? = null
    ): PaymentAddressesResult = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val account = FeedAccount.state.value
        val pub = account.publicKeyHex?.lowercase() ?: return@withContext PaymentAddressesResult.NoAccount

        val targetKaspa: String?
        val targetBase: String?
        if (showOnProfile) {
            targetKaspa = FeedAccount.walletAddress(app)?.trim()?.lowercase()
                ?.takeIf { KaspaAddress.isValid(it) }
                ?: return@withContext PaymentAddressesResult.InvalidAddress
            targetBase = ProfileMetadata.parseValidBaseAddress(BaseWalletRuntime.baseAddress(app))
                ?: return@withContext PaymentAddressesResult.InvalidAddress
        } else {
            targetKaspa = null
            targetBase = null
        }

        val loaded = OwnProfile.load(app, pub, account.createdHere)
        if (loaded.status != OwnProfileLoad.Status.READY) {
            val msg = if (loaded.status == OwnProfileLoad.Status.NOT_FOUND) {
                "No profile found yet. Save your profile first, then try again."
            } else {
                "Couldn't load your profile. Try again."
            }
            return@withContext PaymentAddressesResult.LoadFailed(msg)
        }

        if (!FeedAccount.state.value.publicKeyHex.equals(pub, ignoreCase = true)) {
            return@withContext PaymentAddressesResult.NoAccount
        }
        if (showOnProfile &&
            (!FeedAccount.walletAddress(app).equals(targetKaspa, ignoreCase = true) ||
                ProfileMetadata.parseValidBaseAddress(BaseWalletRuntime.baseAddress(app)) != targetBase)
        ) {
            return@withContext PaymentAddressesResult.NoAccount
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
                kaspaAddressOverride = targetKaspa,
                expectedPubkeyHex = pub,
                baseAddressOverride = targetBase,
                removePaymentAddresses = !showOnProfile
            )
        ) {
            is Result.Sent -> {
                if (FeedAccount.state.value.publicKeyHex.equals(pub, ignoreCase = true)) {
                    if (showOnProfile && targetKaspa != null &&
                        FeedAccount.walletAddress(app).equals(targetKaspa, ignoreCase = true)
                    ) {
                        KaspaPreferenceManager.saveAddress(app, targetKaspa)
                        FeedAccount.setKaspaInProfile(app, true)
                    } else if (!showOnProfile) {
                        FeedAccount.setKaspaInProfile(app, false)
                    }
                }
                PaymentAddressesResult.Updated(published = showOnProfile, confirmed = r.confirmed)
            }
            is Result.Failed -> PaymentAddressesResult.Failed(r.reason)
            Result.NoAccount -> PaymentAddressesResult.NoAccount
        }
    }

    suspend fun publish(
        context: Context,
        base: JsonObject?,
        baseCreatedAt: Int,
        edits: ProfileEdits,
        kaspaAddressOverride: String? = null,
        expectedPubkeyHex: String? = null,
        baseAddressOverride: String? = null,
        removePaymentAddresses: Boolean = false
    ): Result {
        val account = FeedAccount.state.value
        val pub = account.publicKeyHex?.lowercase() ?: return Result.NoAccount
        if (expectedPubkeyHex != null && !pub.equals(expectedPubkeyHex.trim(), ignoreCase = true)) {
            return Result.NoAccount
        }
        val priv = FeedAccount.privateKeyHex(context) ?: return Result.Failed("The key could not be read from storage.")
        val kaspa: String?
        val baseAddr: String?
        if (removePaymentAddresses) {
            kaspa = null
            baseAddr = null
        } else {
            val existingKaspa = base?.get(ProfileMetadata.KASPA_FIELD)
                ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
                ?.asString
                ?.trim()
                ?.lowercase()
                ?.takeIf { KaspaAddress.isValid(it) }
            val kaspaOverride = kaspaAddressOverride?.trim()?.lowercase()?.takeIf { KaspaAddress.isValid(it) }
            kaspa = kaspaOverride ?: existingKaspa

            val existingBase = base?.get(ProfileMetadata.BASE_FIELD)
                ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
                ?.asString
                ?.let(ProfileMetadata::parseValidBaseAddress)
            val baseOverride = ProfileMetadata.parseValidBaseAddress(baseAddressOverride)
            baseAddr = when {
                baseOverride != null -> baseOverride
                kaspaOverride != null -> null
                else -> existingBase
            }
        }
        val content = ProfileMetadata.buildContent(base, edits, kaspa, baseAddr)
        val now = (System.currentTimeMillis() / 1000).toInt()
        val createdAt = maxOf(now, maxOf(baseCreatedAt, FeedAccount.ownProfileCreatedAt(context)) + 1)
        val event: NostrEvent = try {
            NostrEvent.createMetadata(content, pub, priv, createdAt)
        } catch (e: Exception) {
            return Result.Failed("Signing failed.")
        }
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
