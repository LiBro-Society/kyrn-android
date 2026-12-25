package app.kyrn.base

import app.kyrn.wallet.AssetAmount
import app.kyrn.wallet.AssetId
import java.math.BigInteger

data class BaseFeeQuote(
    val baseFeePerGas: BigInteger,
    val maxPriorityFeePerGas: BigInteger,
    val maxFeePerGas: BigInteger,
    val gasLimit: BigInteger,
    val l1FeeCeilingWei: BigInteger,
    val l1FeeEstimateWei: BigInteger = l1FeeCeilingWei
) {
    init {
        require(baseFeePerGas >= BigInteger.ZERO) { "baseFeePerGas must be non-negative" }
        require(maxPriorityFeePerGas >= BigInteger.ZERO) { "maxPriorityFeePerGas must be non-negative" }
        require(maxFeePerGas > BigInteger.ZERO) { "maxFeePerGas must be positive" }
        require(maxPriorityFeePerGas <= maxFeePerGas) { "maxPriorityFeePerGas must not exceed maxFeePerGas" }
        require(gasLimit > BigInteger.ZERO) { "gasLimit must be positive" }
        require(l1FeeCeilingWei >= BigInteger.ZERO) { "l1FeeCeilingWei must be non-negative" }
        require(l1FeeEstimateWei >= BigInteger.ZERO) { "l1FeeEstimateWei must be non-negative" }
        require(l1FeeEstimateWei <= l1FeeCeilingWei) { "l1FeeEstimateWei must not exceed l1FeeCeilingWei" }
    }

    val feeCeilingWei: BigInteger
        get() = gasLimit.multiply(maxFeePerGas).add(l1FeeCeilingWei)

    val feeCeiling: AssetAmount
        get() = AssetAmount(AssetId.ETH_BASE, feeCeilingWei)

    val likelyFeeWei: BigInteger
        get() {
            val effectiveGasPrice = baseFeePerGas.add(maxPriorityFeePerGas).min(maxFeePerGas)
            return gasLimit.multiply(effectiveGasPrice).add(l1FeeEstimateWei)
        }

    val likelyFee: AssetAmount
        get() = AssetAmount(AssetId.ETH_BASE, likelyFeeWei)

    val exceedsMaxTotalFee: Boolean
        get() = feeCeilingWei > BaseConstants.MAX_TOTAL_FEE_WEI
}

data class BaseCancelFeeQuote(
    val maxFeePerGas: BigInteger,
    val maxPriorityFeePerGas: BigInteger,
    val l1FeeCeilingWei: BigInteger,
    val totalCeilingWei: BigInteger,
    val overLimit: Boolean = totalCeilingWei > BaseConstants.MAX_TOTAL_FEE_WEI
) {
    init {
        require(maxPriorityFeePerGas >= BigInteger.ZERO) { "maxPriorityFeePerGas must be non-negative" }
        require(maxFeePerGas > BigInteger.ZERO) { "maxFeePerGas must be positive" }
        require(maxPriorityFeePerGas <= maxFeePerGas) { "maxPriorityFeePerGas must not exceed maxFeePerGas" }
        require(l1FeeCeilingWei >= BigInteger.ZERO) { "l1FeeCeilingWei must be non-negative" }
        val expectedTotal = BaseConstants.ETH_SEND_MIN_GAS_LIMIT.multiply(maxFeePerGas).add(l1FeeCeilingWei)
        require(totalCeilingWei == expectedTotal) {
            "totalCeilingWei ($totalCeilingWei) must equal 21000 * maxFeePerGas + l1FeeCeilingWei ($expectedTotal)"
        }
        require(overLimit == (totalCeilingWei > BaseConstants.MAX_TOTAL_FEE_WEI)) {
            "overLimit must match totalCeilingWei > MAX_TOTAL_FEE_WEI"
        }
    }

    val totalCeiling: AssetAmount
        get() = AssetAmount(AssetId.ETH_BASE, totalCeilingWei)
}

object BaseFeeModel {
    const val BASE_FEE_MULTIPLIER: Long = 2L
    const val USDC_GAS_LIMIT_NUMERATOR: Long = 6L
    const val USDC_GAS_LIMIT_DENOMINATOR: Long = 5L
    const val L1_FEE_FALLBACK_NUMERATOR: Long = 5L
    const val L1_FEE_FALLBACK_DENOMINATOR: Long = 4L

    fun quote(
        asset: AssetId,
        baseFeePerGas: BigInteger,
        maxPriorityFeePerGas: BigInteger,
        estimatedGas: BigInteger,
        l1FeeUpperBoundWei: BigInteger? = null,
        l1FeeWei: BigInteger? = null
    ): BaseFeeQuote {
        requireBaseAsset(asset)
        require(baseFeePerGas >= BigInteger.ZERO) { "baseFeePerGas must be non-negative" }
        require(maxPriorityFeePerGas >= BigInteger.ZERO) { "maxPriorityFeePerGas must be non-negative" }
        require(estimatedGas > BigInteger.ZERO) { "estimatedGas must be positive" }
        require(l1FeeUpperBoundWei != null || l1FeeWei != null) {
            "Either l1FeeUpperBoundWei or l1FeeWei is required"
        }
        if (l1FeeUpperBoundWei != null) {
            require(l1FeeUpperBoundWei >= BigInteger.ZERO) { "l1FeeUpperBoundWei must be non-negative" }
        }
        if (l1FeeWei != null) {
            require(l1FeeWei >= BigInteger.ZERO) { "l1FeeWei must be non-negative" }
        }

        val maxFeePerGas = baseFeePerGas
            .multiply(BigInteger.valueOf(BASE_FEE_MULTIPLIER))
            .add(maxPriorityFeePerGas)
        require(maxFeePerGas > BigInteger.ZERO) { "maxFeePerGas must be positive" }

        val gasLimit = computeGasLimit(asset, estimatedGas)

        val l1FeeCeilingWei: BigInteger
        val l1FeeEstimateWei: BigInteger
        if (l1FeeUpperBoundWei != null) {
            l1FeeCeilingWei = l1FeeUpperBoundWei
            l1FeeEstimateWei = l1FeeWei?.min(l1FeeUpperBoundWei) ?: l1FeeUpperBoundWei
        } else {
            val l1 = l1FeeWei!!
            l1FeeCeilingWei = l1FeeCeilingFromEstimate(l1)
            l1FeeEstimateWei = l1
        }

        return BaseFeeQuote(
            baseFeePerGas = baseFeePerGas,
            maxPriorityFeePerGas = maxPriorityFeePerGas,
            maxFeePerGas = maxFeePerGas,
            gasLimit = gasLimit,
            l1FeeCeilingWei = l1FeeCeilingWei,
            l1FeeEstimateWei = l1FeeEstimateWei
        )
    }

    fun computeGasLimit(asset: AssetId, estimatedGas: BigInteger): BigInteger {
        requireBaseAsset(asset)
        require(estimatedGas > BigInteger.ZERO) { "estimatedGas must be positive" }
        return when (asset) {
            AssetId.USDC_BASE -> ceilMultiplyDivide(
                estimatedGas,
                USDC_GAS_LIMIT_NUMERATOR,
                USDC_GAS_LIMIT_DENOMINATOR
            )
            AssetId.ETH_BASE -> estimatedGas.max(BaseConstants.ETH_SEND_MIN_GAS_LIMIT)
            AssetId.KAS -> throw IllegalArgumentException("Unsupported asset: ${asset.wireId}")
        }
    }

    fun l1FeeCeilingFromEstimate(l1FeeWei: BigInteger): BigInteger {
        require(l1FeeWei >= BigInteger.ZERO) { "l1FeeWei must be non-negative" }
        return ceilMultiplyDivide(
            l1FeeWei,
            L1_FEE_FALLBACK_NUMERATOR,
            L1_FEE_FALLBACK_DENOMINATOR
        )
    }

    fun ethFeeReserveWei(usdcFeeCeilingWei: BigInteger): BigInteger {
        require(usdcFeeCeilingWei >= BigInteger.ZERO) { "usdcFeeCeilingWei must be non-negative" }
        val scaled = usdcFeeCeilingWei.multiply(
            BigInteger.valueOf(BaseConstants.ETH_RESERVE_USDC_FEE_MULTIPLIER.toLong())
        )
        return scaled.max(BaseConstants.MIN_ETH_RESERVE_WEI)
    }

    fun ethFeeReserve(usdcFeeQuote: BaseFeeQuote): AssetAmount =
        AssetAmount(AssetId.ETH_BASE, ethFeeReserveWei(usdcFeeQuote.feeCeilingWei))

    fun lowEthWarningThresholdWei(usdcFeeCeilingWei: BigInteger): BigInteger {
        require(usdcFeeCeilingWei >= BigInteger.ZERO) { "usdcFeeCeilingWei must be non-negative" }
        return usdcFeeCeilingWei.multiply(
            BigInteger.valueOf(BaseConstants.LOW_ETH_WARNING_USDC_TRANSFERS.toLong())
        )
    }

    fun isLowEthWarning(remainingEthWei: BigInteger, usdcFeeCeilingWei: BigInteger): Boolean {
        require(remainingEthWei >= BigInteger.ZERO) { "remainingEthWei must be non-negative" }
        return remainingEthWei < lowEthWarningThresholdWei(usdcFeeCeilingWei)
    }

    fun isLowEthWarning(remainingEth: AssetAmount, usdcFeeQuote: BaseFeeQuote): Boolean {
        require(remainingEth.asset == AssetId.ETH_BASE) {
            "Expected ETH_BASE amount, got ${remainingEth.asset.wireId}"
        }
        return isLowEthWarning(remainingEth.units, usdcFeeQuote.feeCeilingWei)
    }

    fun maxEthSendWei(
        ethBalanceWei: BigInteger,
        ethFeeCeilingWei: BigInteger,
        usdcFeeCeilingWei: BigInteger
    ): BigInteger {
        require(ethBalanceWei >= BigInteger.ZERO) { "ethBalanceWei must be non-negative" }
        require(ethFeeCeilingWei >= BigInteger.ZERO) { "ethFeeCeilingWei must be non-negative" }
        val reserveWei = ethFeeReserveWei(usdcFeeCeilingWei)
        val available = ethBalanceWei.subtract(ethFeeCeilingWei.add(reserveWei))
        return if (available > BigInteger.ZERO) available else BigInteger.ZERO
    }

    fun maxSendAmount(
        asset: AssetId,
        ethBalance: AssetAmount,
        usdcBalance: AssetAmount,
        sendFeeQuote: BaseFeeQuote,
        usdcFeeQuote: BaseFeeQuote = sendFeeQuote
    ): AssetAmount {
        requireBaseAsset(asset)
        require(ethBalance.asset == AssetId.ETH_BASE) {
            "Expected ETH_BASE balance, got ${ethBalance.asset.wireId}"
        }
        require(usdcBalance.asset == AssetId.USDC_BASE) {
            "Expected USDC_BASE balance, got ${usdcBalance.asset.wireId}"
        }
        return when (asset) {
            AssetId.ETH_BASE -> AssetAmount(
                AssetId.ETH_BASE,
                maxEthSendWei(
                    ethBalanceWei = ethBalance.units,
                    ethFeeCeilingWei = sendFeeQuote.feeCeilingWei,
                    usdcFeeCeilingWei = usdcFeeQuote.feeCeilingWei
                )
            )
            AssetId.USDC_BASE -> usdcBalance
            AssetId.KAS -> throw IllegalArgumentException("Unsupported asset: ${asset.wireId}")
        }
    }

    private fun requireBaseAsset(asset: AssetId) {
        require(asset == AssetId.USDC_BASE || asset == AssetId.ETH_BASE) {
            "BaseFeeModel only supports USDC_BASE and ETH_BASE, got ${asset.wireId}"
        }
    }

    private fun ceilMultiplyDivide(
        value: BigInteger,
        numerator: Long,
        denominator: Long
    ): BigInteger {
        val denom = BigInteger.valueOf(denominator)
        return value
            .multiply(BigInteger.valueOf(numerator))
            .add(denom.subtract(BigInteger.ONE))
            .divide(denom)
    }
}
