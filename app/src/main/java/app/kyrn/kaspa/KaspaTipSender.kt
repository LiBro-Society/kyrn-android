package app.kyrn.kaspa

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import app.kyrn.kaspa.core.KaspaPaymentLink

data class KaspaTipRequest(val address: String, val amountSompi: Long?)

enum class KaspaSendResult { LAUNCHED, NO_WALLET, INVALID }

interface KaspaTipSender {
    fun isAvailable(context: Context): Boolean
    fun send(context: Context, request: KaspaTipRequest): KaspaSendResult
}

object ExternalWalletSender : KaspaTipSender {
    private fun intentFor(link: String) =
        Intent(Intent.ACTION_VIEW, Uri.parse(link))
            .addCategory(Intent.CATEGORY_BROWSABLE)

    @Suppress("DEPRECATION")
    override fun isAvailable(context: Context): Boolean = try {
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

val CurrentKaspaTipSender: KaspaTipSender = ExternalWalletSender
