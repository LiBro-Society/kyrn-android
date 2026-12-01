package com.bitchat.android.kaspa

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import com.bitchat.android.kaspa.core.KaspaPaymentLink

/** What to pay. [amountSompi] null means "address only, the person types the amount in the wallet". */
data class KaspaTipRequest(val address: String, val amountSompi: Long?)

enum class KaspaSendResult { LAUNCHED, NO_WALLET, INVALID }

/**
 * External-wallet fallback sender interface for handing a kaspa: payment link to an installed wallet app.
 * LAUNCHED only means the hand-off happened.
 */
interface KaspaTipSender {
    fun isAvailable(context: Context): Boolean
    fun send(context: Context, request: KaspaTipRequest): KaspaSendResult
}

/** Hands the payment to whatever installed app handles `kaspa:` links (for example Kaspium). */
object ExternalWalletSender : KaspaTipSender {
    private fun intentFor(link: String) =
        Intent(Intent.ACTION_VIEW, Uri.parse(link))
            .addCategory(Intent.CATEGORY_BROWSABLE)

    @Suppress("DEPRECATION")
    override fun isAvailable(context: Context): Boolean = try {
        // Needs the <queries> entry in the manifest on Android 11+.
        context.packageManager.queryIntentActivities(intentFor("kaspa:probe"), 0).isNotEmpty()
    } catch (e: Exception) {
        false
    }

    override fun send(context: Context, request: KaspaTipRequest): KaspaSendResult {
        val link = KaspaPaymentLink.build(request.address, request.amountSompi) ?: return KaspaSendResult.INVALID
        return try {
            context.startActivity(intentFor(link).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            KaspaSendResult.LAUNCHED
        } catch (e: ActivityNotFoundException) {
            KaspaSendResult.NO_WALLET
        } catch (e: SecurityException) {
            KaspaSendResult.NO_WALLET
        }
    }
}

/** Default external-wallet fallback sender. */
val CurrentKaspaTipSender: KaspaTipSender = ExternalWalletSender
