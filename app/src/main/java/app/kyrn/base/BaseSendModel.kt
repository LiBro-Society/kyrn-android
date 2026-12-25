package app.kyrn.base

import app.kyrn.wallet.AssetAmount
import app.kyrn.wallet.AssetId
import java.math.BigDecimal
import java.math.BigInteger

enum class BaseSendKind {
    SEND,
    TIP,
    CHAT_PAY,
    CANCEL
}

sealed class BaseSendAmountInput {
    data class Typed(val text: String) : BaseSendAmountInput()
    data class Exact(val amount: AssetAmount) : BaseSendAmountInput()
    data object Max : BaseSendAmountInput()
}

enum class BaseSendBlockReason {
    NO_FEE_QUOTE,
    FEES_TOO_HIGH,
    INSUFFICIENT_ETH_FOR_FEE,
    INSUFFICIENT_BALANCE,
    AMOUNT_TOO_SMALL
}

data class BaseSendEvaluation(
    val asset: AssetId,
    val sendKind: BaseSendKind,
    val amountToSend: AssetAmount?,
    val amountUsd: BigDecimal?,
    val amountUsdText: String?,
    val feeCeilingEth: AssetAmount?,
    val feeCeilingUsd: BigDecimal?,
    val feeCeilingUsdText: String?,
    val feeLikelyEth: AssetAmount?,
    val feeLikelyUsd: BigDecimal?,
    val feeLikelyUsdText: String?,
    val ethForFeesBalance: AssetAmount,
    val ethForFeesUsd: BigDecimal?,
    val ethForFeesUsdText: String?,
    val ethReserve: AssetAmount?,
    val remainingEthAfterSend: AssetAmount?,
    val lowEthWarning: Boolean,
    val blockReason: BaseSendBlockReason?,
    val showHowToGetEth: Boolean
) {
    val canSend: Boolean
        get() = blockReason == null && amountToSend != null && amountToSend.isPositive

    val feesTooHighMessage: String?
        get() = if (blockReason == BaseSendBlockReason.FEES_TOO_HIGH) {
            BaseConstants.FEES_TOO_HIGH_MESSAGE
        } else {
            null
        }
}

object BaseSendModel {
    fun evaluate(
        asset: AssetId,
        amountInput: BaseSendAmountInput,
        ethBalance: AssetAmount,
        usdcBalance: AssetAmount,
        feeQuote: BaseFeeQuote?,
        prices: PriceSnapshot? = null,
        usdcFeeQuote: BaseFeeQuote? = null,
        sendKind: BaseSendKind = BaseSendKind.SEND,
        nowMs: Long? = null
    ): BaseSendEvaluation {
        require(asset == AssetId.USDC_BASE || asset == AssetId.ETH_BASE) {
            "BaseSendModel only supports USDC_BASE and ETH_BASE, got ${asset.wireId}"
        }
        require(sendKind != BaseSendKind.CANCEL) {
            "BaseSendModel.evaluate does not support CANCEL"
        }
        require(ethBalance.asset == AssetId.ETH_BASE) {
            "ethBalance must be ETH_BASE, got ${ethBalance.asset.wireId}"
        }
        require(usdcBalance.asset == AssetId.USDC_BASE) {
            "usdcBalance must be USDC_BASE, got ${usdcBalance.asset.wireId}"
        }
        if (amountInput is BaseSendAmountInput.Exact) {
            require(amountInput.amount.asset == asset) {
                "Amount asset ${amountInput.amount.asset.wireId} does not match send asset ${asset.wireId}"
            }
        }

        val referenceUsdcFeeQuote = usdcFeeQuote ?: feeQuote
        val applyEthReserve = asset == AssetId.ETH_BASE && when (sendKind) {
            BaseSendKind.TIP,
            BaseSendKind.CHAT_PAY -> true
            BaseSendKind.SEND -> amountInput is BaseSendAmountInput.Max
            BaseSendKind.CANCEL -> throw IllegalArgumentException(
                "BaseSendModel.evaluate does not support CANCEL"
            )
        }
        val ethReserveWei = if (applyEthReserve && referenceUsdcFeeQuote != null) {
            BaseFeeModel.ethFeeReserveWei(referenceUsdcFeeQuote.feeCeilingWei)
        } else {
            null
        }

        val amountToSend: AssetAmount? = when (amountInput) {
            is BaseSendAmountInput.Typed -> AssetAmount.parse(asset, amountInput.text)
            is BaseSendAmountInput.Exact -> amountInput.amount
            is BaseSendAmountInput.Max -> when (asset) {
                AssetId.USDC_BASE -> usdcBalance
                AssetId.ETH_BASE -> if (feeQuote != null && referenceUsdcFeeQuote != null) {
                    BaseFeeModel.maxSendAmount(
                        asset = AssetId.ETH_BASE,
                        ethBalance = ethBalance,
                        usdcBalance = usdcBalance,
                        sendFeeQuote = feeQuote,
                        usdcFeeQuote = referenceUsdcFeeQuote
                    )
                } else {
                    null
                }
                AssetId.KAS -> error("Unreachable asset: ${asset.wireId}")
            }
        }

        val ethCannotCoverFee = feeQuote != null && ethBalance.units < feeQuote.feeCeilingWei

        val remainingEthAfterSendWei: BigInteger? = if (feeQuote == null) {
            null
        } else {
            when (asset) {
                AssetId.USDC_BASE ->
                    ethBalance.units.subtract(feeQuote.feeCeilingWei).max(BigInteger.ZERO)
                AssetId.ETH_BASE -> {
                    val spendUnits = amountToSend?.units ?: BigInteger.ZERO
                    val directEthNeeded = spendUnits.add(feeQuote.feeCeilingWei)
                    if (spendUnits > BigInteger.ZERO && directEthNeeded <= ethBalance.units) {
                        ethBalance.units.subtract(directEthNeeded)
                    } else {
                        ethBalance.units.subtract(feeQuote.feeCeilingWei).max(BigInteger.ZERO)
                    }
                }
                AssetId.KAS -> error("Unreachable asset: ${asset.wireId}")
            }
        }

        val lowEthWarning = if (remainingEthAfterSendWei != null && referenceUsdcFeeQuote != null) {
            BaseFeeModel.isLowEthWarning(
                remainingEthWei = remainingEthAfterSendWei,
                usdcFeeCeilingWei = referenceUsdcFeeQuote.feeCeilingWei
            )
        } else {
            false
        }

        val showHowToGetEth = ethCannotCoverFee || lowEthWarning

        val blockReason: BaseSendBlockReason? = when {
            feeQuote == null -> BaseSendBlockReason.NO_FEE_QUOTE
            feeQuote.exceedsMaxTotalFee -> BaseSendBlockReason.FEES_TOO_HIGH
            ethCannotCoverFee -> BaseSendBlockReason.INSUFFICIENT_ETH_FOR_FEE
            amountInput is BaseSendAmountInput.Max -> {
                if (amountToSend == null || amountToSend.isZero) {
                    BaseSendBlockReason.INSUFFICIENT_BALANCE
                } else {
                    null
                }
            }
            amountToSend == null || amountToSend.isZero -> BaseSendBlockReason.AMOUNT_TOO_SMALL
            asset == AssetId.USDC_BASE -> {
                if (amountToSend.units > usdcBalance.units) {
                    BaseSendBlockReason.INSUFFICIENT_BALANCE
                } else {
                    null
                }
            }
            else -> {
                val requiredEthWei = amountToSend.units
                    .add(feeQuote.feeCeilingWei)
                    .add(ethReserveWei ?: BigInteger.ZERO)
                if (requiredEthWei > ethBalance.units) {
                    BaseSendBlockReason.INSUFFICIENT_BALANCE
                } else {
                    null
                }
            }
        }

        val feeCeilingEth = feeQuote?.feeCeiling
        val feeLikelyEth = feeQuote?.likelyFee

        val amountUsd = amountToSend?.let { prices?.usdValueOf(it, nowMs) }
        val feeCeilingUsd = feeCeilingEth?.let { prices?.usdValueOf(it, nowMs) }
        val feeLikelyUsd = feeLikelyEth?.let { prices?.usdValueOf(it, nowMs) }
        val ethForFeesUsd = prices?.usdValueOf(ethBalance, nowMs)

        return BaseSendEvaluation(
            asset = asset,
            sendKind = sendKind,
            amountToSend = amountToSend,
            amountUsd = amountUsd,
            amountUsdText = amountUsd?.let(PriceFormat::formatUsd),
            feeCeilingEth = feeCeilingEth,
            feeCeilingUsd = feeCeilingUsd,
            feeCeilingUsdText = feeCeilingUsd?.let(PriceFormat::formatUsd),
            feeLikelyEth = feeLikelyEth,
            feeLikelyUsd = feeLikelyUsd,
            feeLikelyUsdText = feeLikelyUsd?.let(PriceFormat::formatUsd),
            ethForFeesBalance = ethBalance,
            ethForFeesUsd = ethForFeesUsd,
            ethForFeesUsdText = ethForFeesUsd?.let(PriceFormat::formatUsd),
            ethReserve = ethReserveWei?.let { AssetAmount(AssetId.ETH_BASE, it) },
            remainingEthAfterSend = remainingEthAfterSendWei?.let { AssetAmount(AssetId.ETH_BASE, it) },
            lowEthWarning = lowEthWarning,
            blockReason = blockReason,
            showHowToGetEth = showHowToGetEth
        )
    }
}
