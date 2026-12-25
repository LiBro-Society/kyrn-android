package app.kyrn.shell

import app.kyrn.kaspa.KaspaPaymentLifecycle
import app.kyrn.kaspa.core.KaspaUnit
import app.kyrn.nostr.DmRecipientKind
import app.kyrn.nostr.Nip17InboxRelays
import app.kyrn.wallet.AssetAmount
import app.kyrn.wallet.AssetId
import java.math.BigInteger

object PaymentNoticeLogic {
    data class Plan(
        val content: String,
        val tags: List<List<String>>,
        val targets: List<String>?
    )

    fun isPlain(kind: DmRecipientKind): Boolean = kind == DmRecipientKind.NIP17

    fun kaspaLine(amountSompi: Long, txId: String, isTip: Boolean = false): String? {
        if (amountSompi <= 0L) return null
        val link = KaspaPaymentLifecycle.explorerTransactionUrl(txId) ?: return null
        return "${verb(isTip)} ${KaspaUnit.plain(amountSompi)} ${KaspaUnit.symbol}: $link"
    }

    fun baseLine(amount: AssetAmount, txHash: String, isTip: Boolean = false): String? {
        if (amount.units.signum() <= 0) return null
        val plain = when (amount.asset) {
            AssetId.USDC_BASE -> amount.toPlainDecimal(minFractionDigits = 2)
            AssetId.ETH_BASE -> amount.toPlainDecimal(minFractionDigits = 0)
            AssetId.KAS -> return null
        }
        val link = BaseWalletUiLogic.basescanTxUrl(txHash) ?: return null
        return "${verb(isTip)} $plain ${amount.asset.symbol} on Base: $link"
    }

    fun baseLine(asset: AssetId, amountUnits: BigInteger, txHash: String, isTip: Boolean = false): String? =
        if (asset == AssetId.KAS || amountUnits.signum() <= 0) null else baseLine(AssetAmount(asset, amountUnits), txHash, isTip)

    inline fun plan(
        kind: DmRecipientKind,
        inboxRelays: List<String>,
        pool: List<String>,
        plainLine: () -> String?,
        appNotice: () -> Pair<String, List<List<String>>>?
    ): Plan? {
        if (isPlain(kind)) {
            val line = plainLine() ?: return null
            return Plan(line, emptyList(), Nip17InboxRelays.sendTargets(kind, inboxRelays, pool))
        }
        val (content, tags) = appNotice() ?: return null
        return Plan(content, tags, null)
    }

    private fun verb(isTip: Boolean): String = if (isTip) "Tipped you" else "Sent you"
}
