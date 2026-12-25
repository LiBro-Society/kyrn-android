package app.kyrn.kaspa

import app.kyrn.kaspa.core.KaspaMass
import app.kyrn.kaspa.core.KaspaPaymentLink
import app.kyrn.kaspa.core.KaspaUnit
import app.kyrn.kaspa.core.KaspaUtxoSelector
import app.kyrn.kaspa.core.SendFeeModel
import app.kyrn.kaspa.core.UtxoEntry
import app.kyrn.kaspa.core.UtxoMath

sealed class TipIssue {
    data object InvalidAmount : TipIssue()
    data class NotEnoughKas(val availableSompi: Long, val requiredSompi: Long) : TipIssue()
    data class StorageMassTooSmall(val minimumTipSompi: Long) : TipIssue()
}

data class TipEvaluation(
    val availableBalanceSompi: Long,
    val amountSompi: Long?,
    val estimatedFeeSompi: Long,
    val issue: TipIssue?,
    val foldedChangeSompi: Long = 0L,
    val foldedChangeNotice: String? = null
) {
    val canSend: Boolean get() = issue == null && amountSompi != null && amountSompi > 0L
}

object KaspaTipSheetModel {
    private val BASE_PRESETS_SOMPI = listOf(
        100_000_000L,
        200_000_000L,
        500_000_000L,
        1_000_000_000L
    )

    private val MIN_TIP_CANDIDATES = listOf(
        20_000_000L,
        50_000_000L,
        100_000_000L,
        200_000_000L,
        500_000_000L,
        1_000_000_000L
    )

    fun amountChips(rememberedDefaultSompi: Long): List<Long> {
        val list = ArrayList<Long>(4)
        if (rememberedDefaultSompi > 0L) {
            list += rememberedDefaultSompi
        }
        for (preset in BASE_PRESETS_SOMPI) {
            if (preset !in list && list.size < 4) list += preset
        }
        return list
    }

    fun initialSelectedAmount(rememberedDefaultSompi: Long): Long =
        if (rememberedDefaultSompi > 0L) rememberedDefaultSompi else 100_000_000L

    fun evaluate(
        spendableUtxos: List<UtxoEntry>,
        amountSompi: Long?,
        feeRateSompiPerGram: Long,
        recipientAddress: String? = null
    ): TipEvaluation {
        val available = UtxoMath.checkedTotal(spendableUtxos.map { it.utxoEntry.amount }) ?: 0L
        val rate = maxOf(KaspaMass.MINIMUM_FEE_RATE_SOMPI_PER_GRAM, feeRateSompiPerGram)
        val recipientScriptLen = KaspaWalletUiModel.recipientScriptLength(recipientAddress)
        val fallbackFee = SendFeeModel.baseFee(
            inputCount = spendableUtxos.size.coerceAtLeast(1),
            feeRateSompiPerGram = rate,
            recipientScriptLen = recipientScriptLen
        )

        if (amountSompi == null || amountSompi <= 0L) {
            return TipEvaluation(available, amountSompi, fallbackFee, TipIssue.InvalidAmount)
        }

        if (spendableUtxos.isEmpty()) {
            val req = try { Math.addExact(amountSompi, fallbackFee) } catch (_: ArithmeticException) { Long.MAX_VALUE }
            return TipEvaluation(0L, amountSompi, fallbackFee, TipIssue.NotEnoughKas(0L, req))
        }

        val selection = try {
            KaspaUtxoSelector.selectUtxosAndCalculateFee(
                utxos = spendableUtxos,
                amountSompi = amountSompi,
                feeRateSompiPerGram = rate,
                payloadBytes = null,
                recipientScriptLen = recipientScriptLen,
                changeScriptLen = SendFeeModel.STANDARD_SCRIPT_LEN
            )
        } catch (_: IllegalStateException) {
            val req = try { Math.addExact(amountSompi, fallbackFee) } catch (_: ArithmeticException) { Long.MAX_VALUE }
            return TipEvaluation(available, amountSompi, fallbackFee, TipIssue.NotEnoughKas(available, req))
        }

        val fee = try {
            Math.addExact(selection.estimatedFee, selection.foldedChangeSompi)
        } catch (_: ArithmeticException) {
            Long.MAX_VALUE
        }
        val foldedNotice = KaspaWalletUiModel.foldedChangeNotice(amountSompi, selection.foldedChangeSompi)
        if (selection.totalSelected < selection.requiredAmount || selection.changeAmount < 0L) {
            return TipEvaluation(
                availableBalanceSompi = available,
                amountSompi = amountSompi,
                estimatedFeeSompi = fee,
                issue = TipIssue.NotEnoughKas(available, selection.requiredAmount),
                foldedChangeSompi = selection.foldedChangeSompi,
                foldedChangeNotice = foldedNotice
            )
        }

        val inputAmounts = selection.selectedUtxos.map { it.utxoEntry.amount }
        val recipientAmounts = listOf(selection.finalAmount)
        val changeFits = selection.changeAmount <= 0L ||
            KaspaUtxoSelector.changeIsKeptOrFoldable(inputAmounts, recipientAmounts, selection.changeAmount)
        val outAmounts = if (selection.changeAmount > 0L && selection.changeOutputPriced &&
            KaspaMass.fitsStorageMass(inputAmounts, recipientAmounts + selection.changeAmount)
        ) {
            recipientAmounts + selection.changeAmount
        } else {
            recipientAmounts
        }
        if (selection.storageMassBlocked || !changeFits || !KaspaMass.fitsStorageMass(inputAmounts, outAmounts)) {
            val minTip = smallestValidTipSompi(spendableUtxos, rate, recipientScriptLen)
            return TipEvaluation(
                availableBalanceSompi = available,
                amountSompi = amountSompi,
                estimatedFeeSompi = fee,
                issue = TipIssue.StorageMassTooSmall(minTip),
                foldedChangeSompi = selection.foldedChangeSompi,
                foldedChangeNotice = foldedNotice
            )
        }

        return TipEvaluation(
            availableBalanceSompi = available,
            amountSompi = amountSompi,
            estimatedFeeSompi = fee,
            issue = null,
            foldedChangeSompi = selection.foldedChangeSompi,
            foldedChangeNotice = foldedNotice
        )
    }

    fun smallestValidTipSompi(
        spendableUtxos: List<UtxoEntry>,
        feeRateSompiPerGram: Long,
        recipientScriptLen: Int = SendFeeModel.STANDARD_SCRIPT_LEN
    ): Long {
        if (spendableUtxos.isEmpty()) return KaspaPaymentLink.MIN_TIP_SOMPI
        for (candidate in MIN_TIP_CANDIDATES) {
            val sel = runCatching {
                KaspaUtxoSelector.selectUtxosAndCalculateFee(
                    utxos = spendableUtxos,
                    amountSompi = candidate,
                    feeRateSompiPerGram = feeRateSompiPerGram,
                    payloadBytes = null,
                    recipientScriptLen = recipientScriptLen,
                    changeScriptLen = SendFeeModel.STANDARD_SCRIPT_LEN
                )
            }.getOrNull() ?: continue
            val inputs = sel.selectedUtxos.map { it.utxoEntry.amount }
            if (sel.totalSelected >= sel.requiredAmount &&
                !sel.storageMassBlocked &&
                (sel.changeAmount <= 0L || KaspaUtxoSelector.changeIsKeptOrFoldable(inputs, listOf(candidate), sel.changeAmount))
            ) {
                return candidate
            }
        }
        return MIN_TIP_CANDIDATES.last()
    }

    fun formatChipLabel(sompi: Long): String = "${KaspaUnit.plain(sompi)} KAS"
}
