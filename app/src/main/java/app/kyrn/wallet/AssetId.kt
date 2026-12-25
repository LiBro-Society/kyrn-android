package app.kyrn.wallet

import java.math.BigDecimal
import java.math.BigInteger

enum class AssetId(
    val decimals: Int,
    val wireId: String,
    val symbol: String
) {
    KAS(decimals = 8, wireId = "kas", symbol = "KAS"),
    USDC_BASE(decimals = 6, wireId = "usdc_base", symbol = "USDC"),
    ETH_BASE(decimals = 18, wireId = "eth_base", symbol = "ETH");

    val unitScale: BigInteger = BigInteger.TEN.pow(decimals)

    companion object {
        fun fromWireId(wireId: String?): AssetId? = when (wireId) {
            "kas" -> KAS
            "usdc_base" -> USDC_BASE
            "eth_base" -> ETH_BASE
            else -> null
        }
    }
}

data class AssetAmount(
    val asset: AssetId,
    val units: BigInteger
) : Comparable<AssetAmount> {
    init {
        require(units >= BigInteger.ZERO) { "Amount units must be non-negative" }
    }

    val isZero: Boolean
        get() = units == BigInteger.ZERO

    val isPositive: Boolean
        get() = units > BigInteger.ZERO

    operator fun plus(other: AssetAmount): AssetAmount {
        requireSameAsset(other)
        return AssetAmount(asset, units.add(other.units))
    }

    operator fun minus(other: AssetAmount): AssetAmount {
        requireSameAsset(other)
        val diff = units.subtract(other.units)
        require(diff >= BigInteger.ZERO) { "Subtraction would underflow ${asset.wireId} amount" }
        return AssetAmount(asset, diff)
    }

    override operator fun compareTo(other: AssetAmount): Int {
        requireSameAsset(other)
        return units.compareTo(other.units)
    }

    fun toPlainDecimal(minFractionDigits: Int = 0): String {
        require(minFractionDigits in 0..asset.decimals) {
            "minFractionDigits ($minFractionDigits) must be in 0..${asset.decimals}"
        }
        val (whole, remainder) = units.divideAndRemainder(asset.unitScale)
        if (remainder == BigInteger.ZERO) {
            return if (minFractionDigits == 0) {
                whole.toString()
            } else {
                "$whole.${"0".repeat(minFractionDigits)}"
            }
        }
        val padded = remainder.toString().padStart(asset.decimals, '0')
        val trimmed = padded.trimEnd('0')
        val frac = if (trimmed.length < minFractionDigits) {
            trimmed.padEnd(minFractionDigits, '0')
        } else {
            trimmed
        }
        return "$whole.$frac"
    }

    fun toBigDecimal(): BigDecimal = BigDecimal(units, asset.decimals)

    private fun requireSameAsset(other: AssetAmount) {
        require(asset == other.asset) {
            "Cannot combine ${asset.wireId} with ${other.asset.wireId}"
        }
    }

    companion object {
        private const val MAX_DECIMAL_TEXT_LENGTH = 128

        fun zero(asset: AssetId): AssetAmount = AssetAmount(asset, BigInteger.ZERO)

        fun parse(asset: AssetId, text: String): AssetAmount? {
            val trimmed = text.trim()
            if (trimmed.isEmpty() || trimmed.length > MAX_DECIMAL_TEXT_LENGTH) return null

            val dotIdx = trimmed.indexOf('.')
            if (dotIdx >= 0 && trimmed.indexOf('.', dotIdx + 1) >= 0) return null

            val wholeStr = if (dotIdx >= 0) trimmed.substring(0, dotIdx) else trimmed
            val fracStr = if (dotIdx >= 0) trimmed.substring(dotIdx + 1) else ""

            if (wholeStr.isEmpty() && fracStr.isEmpty()) return null
            if (fracStr.length > asset.decimals) return null
            if (!wholeStr.all { it in '0'..'9' } || !fracStr.all { it in '0'..'9' }) return null

            val whole = if (wholeStr.isEmpty()) BigInteger.ZERO else BigInteger(wholeStr)
            val paddedFrac = fracStr.padEnd(asset.decimals, '0')
            val frac = if (paddedFrac.isEmpty()) BigInteger.ZERO else BigInteger(paddedFrac)
            val units = whole.multiply(asset.unitScale).add(frac)
            return AssetAmount(asset, units)
        }
    }
}
