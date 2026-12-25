package app.kyrn.shell

import app.kyrn.base.BaseConstants
import app.kyrn.base.BaseFeeModel
import app.kyrn.base.BaseFeeQuote
import app.kyrn.base.BaseSendBlockReason
import app.kyrn.base.BaseSendEvaluation
import app.kyrn.base.BaseSendOutcome
import app.kyrn.base.BaseWalletEngine
import app.kyrn.base.BaseWalletSnapshot
import app.kyrn.base.Eip55
import app.kyrn.base.PriceSnapshot
import app.kyrn.feed.ProfileData
import app.kyrn.kaspa.SendOutcome
import app.kyrn.kaspa.core.KaspaAddress
import app.kyrn.kaspa.core.KaspaUnit
import app.kyrn.wallet.AssetAmount
import app.kyrn.wallet.AssetId
import com.google.gson.JsonObject
import java.math.BigDecimal
import java.math.BigInteger
import java.math.MathContext
import java.math.RoundingMode

data class TipChip(
    val amount: AssetAmount,
    val label: String,
    val subLabel: String? = null,
    val isRemembered: Boolean = false
)

sealed class CustomTipValidation {
    data class Valid(val amount: AssetAmount) : CustomTipValidation()
    data class Invalid(val message: String) : CustomTipValidation()

    val amountOrNull: AssetAmount?
        get() = (this as? Valid)?.amount

    val errorOrNull: String?
        get() = (this as? Invalid)?.message
}

data class BaseTipOutcomeDecision(
    val publishReceipt: Boolean,
    val saveRemembered: Boolean,
    val closeSheet: Boolean,
    val toastMessage: String?,
    val inlineError: String?
)

object TipAssetLogic {
    val ASSET_ORDER: List<AssetId> = listOf(AssetId.USDC_BASE, AssetId.KAS, AssetId.ETH_BASE)

    const val ENTER_AMOUNT_MESSAGE: String = "Enter an amount."
    const val MORE_THAN_YOU_HAVE_MESSAGE: String = "More than you have."
    const val TOO_MANY_DECIMALS_MESSAGE: String = "Too many decimal places."
    const val LAST_TIME_LABEL: String = "last time"
    const val TIP_SENT_TOAST: String = "Tip sent"
    const val TIP_PENDING_TOAST: String = "Tip sent. Waiting for the network."

    private const val BRIDGED_BLUESKY_PREFIX: String = "Bridged from Bluesky"
    private const val BRIDGED_MASTODON_PREFIX: String = "Bridged from Mastodon"

    private val ONE_CENT = BigDecimal("0.01")
    private val KAS_DIVIDE_SCALE = 18
    private val KAS_ROUNDING_MANTISSAS = listOf(1L, 2L, 3L, 5L)
    private val MAX_KAS_SOMPI_BIG = BigInteger.valueOf(KaspaUnit.MAX_TYPED_SOMPI)
    private val ETH_SIG_DIGITS = MathContext(6, RoundingMode.DOWN)

    private val TARGET_USD_CHIPS: List<Pair<BigDecimal, String>> = listOf(
        BigDecimal("0.25") to "$0.25",
        BigDecimal.ONE to "$1",
        BigDecimal("5") to "$5"
    )

    private val FIXED_KAS_CHIPS_SOMPI: List<BigInteger> = listOf(
        BigInteger.valueOf(10L * KaspaUnit.SOMPI_PER_KAS),
        BigInteger.valueOf(30L * KaspaUnit.SOMPI_PER_KAS),
        BigInteger.valueOf(200L * KaspaUnit.SOMPI_PER_KAS)
    )

    private val FIXED_USDC_CHIPS: List<Pair<BigInteger, String>> = listOf(
        BigInteger.valueOf(250_000L) to "$0.25",
        BigInteger.valueOf(1_000_000L) to "$1",
        BigInteger.valueOf(5_000_000L) to "$5"
    )

    private val FIXED_ETH_CHIPS_WEI: List<BigInteger> = listOf(
        BigInteger("100000000000000"),
        BigInteger("400000000000000"),
        BigInteger("2000000000000000")
    )

    private val USDC_CONTRACT_BYTES: ByteArray =
        requireNotNull(Eip55.parse(BaseConstants.USDC_CONTRACT)) { "Invalid USDC contract constant" }

    fun isBridged(profile: ProfileData): Boolean {
        if (profile.hasProxyTag) return true
        if (hasRawProxyField(profile.raw)) return true
        val about = profile.about?.trim() ?: return false
        return about.startsWith(BRIDGED_BLUESKY_PREFIX, ignoreCase = true) ||
            about.startsWith(BRIDGED_MASTODON_PREFIX, ignoreCase = true)
    }

    fun eligibleKaspaAddress(profile: ProfileData?): String? {
        if (profile == null || isBridged(profile)) return null
        return profile.kaspaAddress?.trim()?.takeIf { KaspaAddress.isValid(it) }
    }

    fun eligibleBaseAddress(profile: ProfileData?): String? {
        if (profile == null || isBridged(profile)) return null
        return normalizeEligibleBaseAddress(profile.baseAddress)
    }

    fun normalizeEligibleBaseAddress(raw: String?): String? {
        val trimmed = raw?.trim() ?: return null
        val bytes = Eip55.parse(trimmed) ?: return null
        if (Eip55.isZeroAddress(bytes)) return null
        if (bytes.contentEquals(USDC_CONTRACT_BYTES)) return null
        return Eip55.checksum(bytes)
    }

    fun tipEligibility(profile: ProfileData?): Set<AssetId> {
        if (profile == null || isBridged(profile)) return emptySet()
        val hasBase = eligibleBaseAddress(profile) != null
        val hasKas = eligibleKaspaAddress(profile) != null
        val out = LinkedHashSet<AssetId>(3)
        if (hasBase) {
            out.add(AssetId.USDC_BASE)
        }
        if (hasKas) {
            out.add(AssetId.KAS)
        }
        if (hasBase) {
            out.add(AssetId.ETH_BASE)
        }
        return out
    }

    fun canTip(profile: ProfileData?): Boolean = tipEligibility(profile).isNotEmpty()

    fun recipientGetsLine(eligibleAssets: Set<AssetId>): String {
        val labels = ASSET_ORDER.filter { it in eligibleAssets }.map { it.symbol }
        return when (labels.size) {
            0 -> ""
            1 -> "Gets ${labels[0]}"
            2 -> "Gets ${labels[0]} and ${labels[1]}"
            else -> "Gets ${labels.dropLast(1).joinToString(", ")} and ${labels.last()}"
        }
    }

    fun defaultTipAsset(
        recipientAssets: Set<AssetId>,
        rememberedAsset: AssetId?,
        senderHas: (AssetId) -> Boolean
    ): AssetId? {
        if (recipientAssets.isEmpty()) return null
        if (rememberedAsset != null && rememberedAsset in recipientAssets && senderHas(rememberedAsset)) {
            return rememberedAsset
        }
        ASSET_ORDER.firstOrNull { it in recipientAssets && senderHas(it) }?.let { return it }
        return ASSET_ORDER.firstOrNull { it in recipientAssets }
    }

    fun defaultSendAsset(
        baseEnabled: Boolean,
        kasSpendableSompi: Long,
        baseSnapshot: BaseWalletSnapshot?,
        usdcReferenceQuote: BaseFeeQuote? = null
    ): AssetId {
        val availableAssets = if (baseEnabled) ASSET_ORDER.toSet() else setOf(AssetId.KAS)
        return defaultTipAsset(
            recipientAssets = availableAssets,
            rememberedAsset = null
        ) { asset ->
            senderHasBalance(
                asset = asset,
                kasSpendableSompi = kasSpendableSompi,
                baseSnapshot = if (baseEnabled) baseSnapshot else null,
                usdcReferenceQuote = usdcReferenceQuote
            )
        } ?: if (baseEnabled) AssetId.USDC_BASE else AssetId.KAS
    }

    fun senderHasBalance(
        asset: AssetId,
        kasSpendableSompi: Long,
        baseSnapshot: BaseWalletSnapshot?,
        usdcReferenceQuote: BaseFeeQuote? = null
    ): Boolean = when (asset) {
        AssetId.KAS -> kasSpendableSompi > 0L
        AssetId.USDC_BASE -> baseSnapshot != null && baseSnapshot.availableUsdc.isPositive
        AssetId.ETH_BASE -> {
            if (baseSnapshot == null) {
                false
            } else {
                val reserveWei = BaseFeeModel.ethFeeReserveWei(
                    usdcReferenceQuote?.feeCeilingWei ?: BigInteger.ZERO
                )
                baseSnapshot.availableEthWei > reserveWei
            }
        }
    }

    fun tipChips(
        asset: AssetId,
        remembered: AssetAmount?,
        prices: PriceSnapshot,
        nowMs: Long
    ): List<TipChip> {
        val out = ArrayList<TipChip>(4)
        val seenUnits = HashSet<BigInteger>(4)

        val usableRemembered = remembered?.takeIf { it.asset == asset && it.isPositive }
        if (usableRemembered != null) {
            out.add(
                TipChip(
                    amount = usableRemembered,
                    label = rememberedChipLabel(usableRemembered, prices, nowMs),
                    subLabel = LAST_TIME_LABEL,
                    isRemembered = true
                )
            )
            seenUnits.add(usableRemembered.units)
        }

        val standardChips = when (asset) {
            AssetId.KAS -> buildKasStandardChips(prices, nowMs)
            AssetId.USDC_BASE -> buildUsdcStandardChips()
            AssetId.ETH_BASE -> buildEthStandardChips(prices, nowMs)
        }
        for (chip in standardChips) {
            if (seenUnits.add(chip.amount.units)) {
                out.add(chip)
            }
        }
        return out
    }

    fun sanitizeCustomTipInput(raw: String, asset: AssetId): String = when (asset) {
        AssetId.KAS -> KaspaUnit.sanitizeAmountInput(raw)
        AssetId.USDC_BASE,
        AssetId.ETH_BASE -> BaseSendUiLogic.sanitizeAmountInput(raw, asset)
    }

    fun belowTipFloorMessage(asset: AssetId): String? {
        val floor = BaseConstants.minCountedTipUnits(asset) ?: return null
        val symbol = if (asset == AssetId.USDC_BASE) "USDC" else "ETH"
        return "Smallest tip is ${AssetAmount(asset, floor).toPlainDecimal()} $symbol."
    }

    fun validateCustomTipAmount(
        text: String,
        asset: AssetId,
        available: AssetAmount,
        ethReserve: AssetAmount? = null,
        applyTipFloor: Boolean = true
    ): CustomTipValidation {
        require(available.asset == asset) {
            "Available balance asset ${available.asset.wireId} does not match ${asset.wireId}"
        }
        if (ethReserve != null) {
            require(ethReserve.asset == AssetId.ETH_BASE) {
                "ETH reserve must be ETH_BASE, got ${ethReserve.asset.wireId}"
            }
        }
        val normalized = normalizeInputText(text)
        if (normalized.isEmpty()) {
            return CustomTipValidation.Invalid(ENTER_AMOUNT_MESSAGE)
        }
        if (hasTooManyDecimalPlaces(normalized, asset.decimals)) {
            return CustomTipValidation.Invalid(TOO_MANY_DECIMALS_MESSAGE)
        }
        val parsed = AssetAmount.parse(asset, normalized)
            ?: return CustomTipValidation.Invalid(ENTER_AMOUNT_MESSAGE)
        if (!parsed.isPositive) {
            return CustomTipValidation.Invalid(ENTER_AMOUNT_MESSAGE)
        }
        if (asset == AssetId.KAS && parsed.units > MAX_KAS_SOMPI_BIG) {
            return CustomTipValidation.Invalid(MORE_THAN_YOU_HAVE_MESSAGE)
        }
        if (applyTipFloor) {
            val floor = BaseConstants.minCountedTipUnits(asset)
            if (floor != null && parsed.units < floor) {
                return CustomTipValidation.Invalid(belowTipFloorMessage(asset) ?: ENTER_AMOUNT_MESSAGE)
            }
        }
        val maxSpendableUnits = when (asset) {
            AssetId.ETH_BASE -> {
                val reserveWei = ethReserve?.units ?: BaseConstants.MIN_ETH_RESERVE_WEI
                available.units.subtract(reserveWei).max(BigInteger.ZERO)
            }
            AssetId.KAS,
            AssetId.USDC_BASE -> available.units
        }
        if (parsed.units > maxSpendableUnits) {
            return CustomTipValidation.Invalid(MORE_THAN_YOU_HAVE_MESSAGE)
        }
        return CustomTipValidation.Valid(parsed)
    }

    fun tipAmountLabel(amount: AssetAmount, prices: PriceSnapshot, nowMs: Long): String = when (amount.asset) {
        AssetId.USDC_BASE -> "${formatUsdcDollarLabel(amount)} in USDC"
        AssetId.ETH_BASE -> {
            val usd = formatFreshCompactUsd(amount, prices, nowMs)
            if (usd != null) "$usd in ETH" else "${amount.toPlainDecimal()} ETH"
        }
        AssetId.KAS -> {
            val usd = formatFreshCompactUsd(amount, prices, nowMs)
            if (usd != null) "$usd in KAS" else "${amount.toPlainDecimal()} \$KAS"
        }
    }

    fun tipButtonLabel(amount: AssetAmount, prices: PriceSnapshot, nowMs: Long): String =
        "Tip ${tipAmountLabel(amount, prices, nowMs)}"

    fun baseNetworkFeeText(
        evaluation: BaseSendEvaluation?,
        prices: PriceSnapshot,
        nowMs: Long,
        feeQuoteFailed: Boolean
    ): String {
        val likelyEth = evaluation?.feeLikelyEth
        if (likelyEth != null) {
            val freshUsd = if (prices.isFreshFor(AssetId.ETH_BASE, nowMs)) {
                evaluation.feeLikelyUsdText
            } else {
                null
            }
            return when {
                freshUsd != null && freshUsd.startsWith("<") -> "$freshUsd in ETH"
                freshUsd != null -> "about $freshUsd in ETH"
                else -> "about ${BaseWalletUiLogic.formatEthCeilingPlain(likelyEth.units)} ETH"
            }
        }
        return if (feeQuoteFailed) "Unavailable" else "Checking\u2026"
    }

    fun youHaveText(
        asset: AssetId,
        kasAvailableSompi: Long,
        baseSnapshot: BaseWalletSnapshot?
    ): String = when (asset) {
        AssetId.KAS -> BaseWalletUiLogic.formatKasAmount(kasAvailableSompi)
        AssetId.USDC_BASE -> baseSnapshot?.let { BaseWalletUiLogic.formatUsdcAmount(it.availableUsdc) } ?: "\u2014"
        AssetId.ETH_BASE -> baseSnapshot?.let { BaseWalletUiLogic.formatEthAmount(it.availableEth) } ?: "\u2014"
    }

    fun shouldShowAddFunds(blockReason: BaseSendBlockReason?): Boolean =
        blockReason == BaseSendBlockReason.INSUFFICIENT_BALANCE ||
            blockReason == BaseSendBlockReason.INSUFFICIENT_ETH_FOR_FEE

    fun decideBaseTipOutcome(outcome: BaseSendOutcome): BaseTipOutcomeDecision = when (outcome) {
        is BaseSendOutcome.Confirmed -> BaseTipOutcomeDecision(
            publishReceipt = true,
            saveRemembered = true,
            closeSheet = true,
            toastMessage = TIP_SENT_TOAST,
            inlineError = null
        )
        is BaseSendOutcome.Pending -> BaseTipOutcomeDecision(
            publishReceipt = true,
            saveRemembered = true,
            closeSheet = true,
            toastMessage = TIP_PENDING_TOAST,
            inlineError = null
        )
        is BaseSendOutcome.Checking -> BaseTipOutcomeDecision(
            publishReceipt = false,
            saveRemembered = true,
            closeSheet = true,
            toastMessage = outcome.message.trim().ifEmpty { BaseWalletEngine.SENDING_CHECKING_MESSAGE },
            inlineError = null
        )
        is BaseSendOutcome.Failed -> BaseTipOutcomeDecision(
            publishReceipt = false,
            saveRemembered = false,
            closeSheet = false,
            toastMessage = null,
            inlineError = BaseWalletUiLogic.failureText(outcome)
        )
    }

    fun shouldSaveRememberedKasTip(outcome: SendOutcome): Boolean = when (outcome) {
        is SendOutcome.Sent,
        is SendOutcome.QueuedOffline,
        is SendOutcome.OutcomeUnknown -> true
        is SendOutcome.Failed -> false
    }

    internal fun kasSompiFromUsd(usdTarget: BigDecimal, kasUsdPrice: BigDecimal): BigInteger {
        require(usdTarget.signum() > 0) { "usdTarget must be positive" }
        require(kasUsdPrice.signum() > 0) { "kasUsdPrice must be positive" }
        val rawKas = usdTarget.divide(kasUsdPrice, KAS_DIVIDE_SCALE, RoundingMode.HALF_UP)
        val stripped = rawKas.stripTrailingZeros()
        val exp = (stripped.precision() - stripped.scale() - 1).coerceAtLeast(-AssetId.KAS.decimals)

        var bestKas: BigDecimal? = null
        var bestDist: BigDecimal? = null
        for (e in (exp - 1)..(exp + 1)) {
            if (e < -AssetId.KAS.decimals) continue
            for (m in KAS_ROUNDING_MANTISSAS) {
                val candidate = BigDecimal.valueOf(m).scaleByPowerOfTen(e)
                val dist = rawKas.subtract(candidate).abs()
                if (bestDist == null) {
                    bestKas = candidate
                    bestDist = dist
                } else {
                    val cmp = dist.compareTo(bestDist)
                    if (cmp < 0 || (cmp == 0 && candidate.compareTo(bestKas!!) > 0)) {
                        bestKas = candidate
                        bestDist = dist
                    }
                }
            }
        }
        val chosen = bestKas ?: BigDecimal.ONE.scaleByPowerOfTen(-AssetId.KAS.decimals)
        val sompi = chosen
            .movePointRight(AssetId.KAS.decimals)
            .setScale(0, RoundingMode.DOWN)
            .toBigInteger()
        return sompi.max(BigInteger.ONE).min(MAX_KAS_SOMPI_BIG)
    }

    internal fun ethWeiFromUsd(usdTarget: BigDecimal, ethUsdPrice: BigDecimal): BigInteger {
        require(usdTarget.signum() > 0) { "usdTarget must be positive" }
        require(ethUsdPrice.signum() > 0) { "ethUsdPrice must be positive" }
        val ethRounded = usdTarget.divide(ethUsdPrice, ETH_SIG_DIGITS)
        val wei = ethRounded
            .movePointRight(AssetId.ETH_BASE.decimals)
            .setScale(0, RoundingMode.DOWN)
            .toBigInteger()
        return if (wei > BigInteger.ZERO) wei else BigInteger.ONE
    }

    private fun buildKasStandardChips(prices: PriceSnapshot, nowMs: Long): List<TipChip> {
        val kasPrice = if (prices.isFreshFor(AssetId.KAS, nowMs)) prices.kasUsd else null
        return if (kasPrice != null) {
            TARGET_USD_CHIPS.map { (targetUsd, _) ->
                val amt = AssetAmount(AssetId.KAS, kasSompiFromUsd(targetUsd, kasPrice))
                TipChip(
                    amount = amt,
                    label = amt.toPlainDecimal(),
                    subLabel = BaseWalletUiLogic.formatFreshUsd(amt, prices, nowMs),
                    isRemembered = false
                )
            }
        } else {
            FIXED_KAS_CHIPS_SOMPI.map { sompi ->
                val amt = AssetAmount(AssetId.KAS, sompi)
                TipChip(
                    amount = amt,
                    label = amt.toPlainDecimal(),
                    subLabel = null,
                    isRemembered = false
                )
            }
        }
    }

    private fun buildUsdcStandardChips(): List<TipChip> =
        FIXED_USDC_CHIPS.map { (units, label) ->
            TipChip(
                amount = AssetAmount(AssetId.USDC_BASE, units),
                label = label,
                subLabel = null,
                isRemembered = false
            )
        }

    private fun buildEthStandardChips(prices: PriceSnapshot, nowMs: Long): List<TipChip> {
        val ethPrice = if (prices.isFreshFor(AssetId.ETH_BASE, nowMs)) prices.ethUsd else null
        return if (ethPrice != null) {
            TARGET_USD_CHIPS.map { (targetUsd, dollarLabel) ->
                val wei = ethWeiFromUsd(targetUsd, ethPrice).max(BaseConstants.MIN_COUNTED_TIP_ETH_WEI)
                val amt = AssetAmount(AssetId.ETH_BASE, wei)
                TipChip(
                    amount = amt,
                    label = dollarLabel,
                    subLabel = amt.toPlainDecimal(),
                    isRemembered = false
                )
            }
        } else {
            FIXED_ETH_CHIPS_WEI.map { wei ->
                val amt = AssetAmount(AssetId.ETH_BASE, wei)
                TipChip(
                    amount = amt,
                    label = amt.toPlainDecimal(),
                    subLabel = AssetId.ETH_BASE.symbol,
                    isRemembered = false
                )
            }
        }
    }

    private fun rememberedChipLabel(amount: AssetAmount, prices: PriceSnapshot, nowMs: Long): String = when (amount.asset) {
        AssetId.KAS -> amount.toPlainDecimal()
        AssetId.USDC_BASE -> formatUsdcDollarLabel(amount)
        AssetId.ETH_BASE -> formatFreshCompactUsd(amount, prices, nowMs) ?: amount.toPlainDecimal()
    }

    private fun formatUsdcDollarLabel(amount: AssetAmount): String {
        require(amount.asset == AssetId.USDC_BASE) {
            "Expected USDC_BASE amount, got ${amount.asset.wireId}"
        }
        val plain = amount.toPlainDecimal(minFractionDigits = 0)
        val dotIdx = plain.indexOf('.')
        if (dotIdx < 0) return "$$plain"
        val fracLen = plain.length - dotIdx - 1
        return if (fracLen == 1) "$${plain}0" else "$$plain"
    }

    private fun formatFreshCompactUsd(amount: AssetAmount, prices: PriceSnapshot, nowMs: Long): String? {
        if (!prices.isFreshFor(amount.asset, nowMs)) return null
        val usd = prices.usdValueOf(amount, nowMs) ?: return null
        if (usd.compareTo(ONE_CENT) < 0) return null
        val rounded = usd.setScale(2, RoundingMode.HALF_UP)
        val whole = rounded.stripTrailingZeros()
        return if (whole.scale() <= 0) {
            "$${rounded.toBigInteger()}"
        } else {
            "$${rounded.toPlainString()}"
        }
    }

    private fun hasRawProxyField(raw: JsonObject): Boolean {
        if (!raw.has("proxy")) return false
        val el = raw.get("proxy") ?: return false
        if (el.isJsonNull) return false
        if (el.isJsonPrimitive) {
            val prim = el.asJsonPrimitive
            if (prim.isBoolean) return prim.asBoolean
            if (prim.isString) return prim.asString.isNotBlank()
        }
        return true
    }

    private fun normalizeInputText(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        val sb = StringBuilder(trimmed.length)
        for (ch in trimmed) {
            sb.append(
                when (ch) {
                    ',', '\u066B' -> '.'
                    in '\u0660'..'\u0669' -> ('0'.code + (ch.code - 0x0660)).toChar()
                    in '\u06F0'..'\u06F9' -> ('0'.code + (ch.code - 0x06F0)).toChar()
                    else -> ch
                }
            )
        }
        return sb.toString()
    }

    private fun hasTooManyDecimalPlaces(normalized: String, maxDecimals: Int): Boolean {
        val dotIdx = normalized.indexOf('.')
        if (dotIdx < 0) return false
        if (normalized.indexOf('.', dotIdx + 1) >= 0) return false
        val whole = normalized.substring(0, dotIdx)
        val frac = normalized.substring(dotIdx + 1)
        if (whole.isEmpty() && frac.isEmpty()) return false
        if (!whole.all { it in '0'..'9' } || !frac.all { it in '0'..'9' }) return false
        return frac.length > maxDecimals
    }
}
