package app.kyrn.shell

import app.kyrn.base.BaseConstants
import app.kyrn.base.BaseFeeQuote
import app.kyrn.base.BaseSendAmountInput
import app.kyrn.base.BaseSendBlockReason
import app.kyrn.base.BaseSendEvaluation
import app.kyrn.base.BaseSendFailureReason
import app.kyrn.base.BaseSendKind
import app.kyrn.base.BaseSendModel
import app.kyrn.base.BaseSendOutcome
import app.kyrn.base.BaseWalletSnapshot
import app.kyrn.base.Eip55
import app.kyrn.base.PriceSnapshot
import app.kyrn.kaspa.WalletContact
import app.kyrn.ui.screens.wallet.BaseReviewUiState
import app.kyrn.ui.screens.wallet.BaseSendUiState
import app.kyrn.wallet.AssetAmount
import app.kyrn.wallet.AssetId
import java.math.BigInteger

sealed class BaseRecipientValidation {
    data object Empty : BaseRecipientValidation()
    data class Ok(val address: String) : BaseRecipientValidation()
    data class Invalid(val message: String) : BaseRecipientValidation()

    val validAddress: String?
        get() = (this as? Ok)?.address

    val errorMessage: String?
        get() = (this as? Invalid)?.message
}

data class BaseFeeQuoteRequest(
    val asset: AssetId,
    val toAddress: String,
    val amountUnits: BigInteger,
    val exceedsAvailable: Boolean
)

data class BaseSendScreenEvaluation(
    val evaluation: BaseSendEvaluation,
    val uiState: BaseSendUiState
)

data class BaseReviewEvaluation(
    val evaluation: BaseSendEvaluation,
    val uiState: BaseReviewUiState
)

object BaseSendUiLogic {
    const val FEE_QUOTE_DEBOUNCE_MS: Long = 400L

    const val INVALID_RECIPIENT_MESSAGE: String = "Not a valid Base address."
    const val ZERO_ADDRESS_MESSAGE: String = "This address can't receive payments."
    const val USDC_CONTRACT_MESSAGE: String = "This is the USDC contract, not a wallet address."
    const val OWN_ADDRESS_MESSAGE: String = "This is your own address."

    const val BLOCK_CHECKING_FEE: String = "Checking the network fee..."
    const val BLOCK_INSUFFICIENT_ETH_FOR_FEE: String = "Not enough ETH on Base for the network fee."
    const val BLOCK_INSUFFICIENT_BALANCE: String = "More than you have."
    const val BLOCK_AMOUNT_TOO_SMALL: String = "Amount is too small."
    const val QUOTE_ERROR_MESSAGE: String = "Couldn\u2019t check network fees right now. Try again."

    private const val ETHEREUM_SCHEME_PREFIX: String = "ethereum:"
    private const val MAX_INPUT_LENGTH: Int = 32
    private val MAX_INT_BIG: BigInteger = BigInteger.valueOf(Int.MAX_VALUE.toLong())
    private val USDC_CONTRACT_BYTES: ByteArray =
        requireNotNull(Eip55.parse(BaseConstants.USDC_CONTRACT)) { "Invalid USDC contract constant" }

    fun validateBaseRecipient(text: String, ownAddress: String?): BaseRecipientValidation {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return BaseRecipientValidation.Empty
        val bytes = Eip55.parse(trimmed) ?: return BaseRecipientValidation.Invalid(INVALID_RECIPIENT_MESSAGE)
        if (Eip55.isZeroAddress(bytes)) {
            return BaseRecipientValidation.Invalid(ZERO_ADDRESS_MESSAGE)
        }
        if (bytes.contentEquals(USDC_CONTRACT_BYTES)) {
            return BaseRecipientValidation.Invalid(USDC_CONTRACT_MESSAGE)
        }
        val ownBytes = ownAddress?.trim()?.let(Eip55::parse)
        if (ownBytes != null && bytes.contentEquals(ownBytes)) {
            return BaseRecipientValidation.Invalid(OWN_ADDRESS_MESSAGE)
        }
        return BaseRecipientValidation.Ok(Eip55.checksum(bytes))
    }

    fun parseScannedBase(text: String): String? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        val addressPart = if (trimmed.startsWith(ETHEREUM_SCHEME_PREFIX, ignoreCase = true)) {
            val body = trimmed.substring(ETHEREUM_SCHEME_PREFIX.length)
            val sepIdx = body.indexOfAny(charArrayOf('@', '/', '?'))
            if (sepIdx >= 0) body.substring(0, sepIdx) else body
        } else {
            trimmed
        }
        return Eip55.normalize(addressPart)
    }

    fun usdcPaymentsLeft(availableEth: AssetAmount, usdcReferenceQuote: BaseFeeQuote?): Int? {
        require(availableEth.asset == AssetId.ETH_BASE) {
            "Expected ETH_BASE amount, got ${availableEth.asset.wireId}"
        }
        if (usdcReferenceQuote == null) return null
        val ceilingWei = usdcReferenceQuote.feeCeilingWei
        if (ceilingWei <= BigInteger.ZERO) return null
        val count = availableEth.units.divide(ceilingWei)
        return if (count >= MAX_INT_BIG) Int.MAX_VALUE else count.toInt()
    }

    fun lowEthWarningBody(paymentsLeft: Int?): String = when {
        paymentsLeft == null -> "Base fees are paid in ETH."
        paymentsLeft <= 0 -> "Not enough for another USDC payment. Base fees are paid in ETH."
        paymentsLeft == 1 -> "Enough for about 1 more USDC payment. Base fees are paid in ETH."
        else -> "Enough for about $paymentsLeft more USDC payments. Base fees are paid in ETH."
    }

    fun blockText(evaluation: BaseSendEvaluation): String? {
        val reason = evaluation.blockReason ?: return null
        return when (reason) {
            BaseSendBlockReason.NO_FEE_QUOTE -> BLOCK_CHECKING_FEE
            BaseSendBlockReason.FEES_TOO_HIGH ->
                evaluation.feesTooHighMessage ?: BaseConstants.FEES_TOO_HIGH_MESSAGE
            BaseSendBlockReason.INSUFFICIENT_ETH_FOR_FEE -> BLOCK_INSUFFICIENT_ETH_FOR_FEE
            BaseSendBlockReason.INSUFFICIENT_BALANCE -> BLOCK_INSUFFICIENT_BALANCE
            BaseSendBlockReason.AMOUNT_TOO_SMALL -> BLOCK_AMOUNT_TOO_SMALL
        }
    }

    fun outcomeText(outcome: BaseSendOutcome): String = BaseWalletUiLogic.sendOutcomeText(outcome)

    fun canRetryAfterFailure(reason: BaseSendFailureReason): Boolean = when (reason) {
        BaseSendFailureReason.FEE_QUOTE_UNAVAILABLE,
        BaseSendFailureReason.RPC_UNAVAILABLE,
        BaseSendFailureReason.FEES_TOO_HIGH,
        BaseSendFailureReason.INSUFFICIENT_BALANCE,
        BaseSendFailureReason.INSUFFICIENT_ETH_FOR_FEE -> true

        BaseSendFailureReason.WALLET_UNAVAILABLE,
        BaseSendFailureReason.INVALID_RECIPIENT,
        BaseSendFailureReason.INVALID_AMOUNT,
        BaseSendFailureReason.SIGNING_REFUSED,
        BaseSendFailureReason.REJECTED,
        BaseSendFailureReason.WIPED,
        BaseSendFailureReason.PREVIOUS_PAYMENT_PENDING,
        BaseSendFailureReason.DUPLICATE_PAYMENT,
        BaseSendFailureReason.CANNOT_CANCEL,
        BaseSendFailureReason.LEDGER_ERROR -> false
    }

    fun toTextAfterAssetSwitch(
        currentToText: String,
        targetAsset: AssetId,
        ownBaseAddress: String?,
        kasContacts: List<WalletContact> = emptyList(),
        pickedKasContact: WalletContact? = null
    ): String {
        if (currentToText.isBlank()) return ""
        return when (targetAsset) {
            AssetId.KAS -> {
                val resolved = WalletHostLogic.resolveRecipient(currentToText, kasContacts, pickedKasContact)
                if (resolved != null) currentToText else ""
            }
            AssetId.USDC_BASE,
            AssetId.ETH_BASE -> {
                if (validateBaseRecipient(currentToText, ownBaseAddress) is BaseRecipientValidation.Ok) {
                    currentToText
                } else {
                    ""
                }
            }
        }
    }

    fun sanitizeAmountInput(raw: String, asset: AssetId): String {
        val out = StringBuilder(raw.length.coerceAtMost(MAX_INPUT_LENGTH))
        var seenDot = false
        var fracDigits = 0
        for (ch0 in raw) {
            if (out.length >= MAX_INPUT_LENGTH) break
            val ch = normalizeDigitOrSeparator(ch0)
            if (ch == '.') {
                if (!seenDot) {
                    seenDot = true
                    out.append('.')
                }
            } else if (ch in '0'..'9') {
                if (seenDot) {
                    if (fracDigits >= asset.decimals) continue
                    fracDigits++
                }
                out.append(ch)
            }
        }
        return out.toString()
    }

    fun quoteRequestForSend(
        asset: AssetId,
        toText: String,
        ownBaseAddress: String?,
        amountInput: BaseSendAmountInput,
        snapshot: BaseWalletSnapshot
    ): BaseFeeQuoteRequest? {
        requireBaseAsset(asset)
        val target = validateBaseRecipient(toText, ownBaseAddress).validAddress
            ?: ownBaseAddress?.trim()?.let(Eip55::normalize)
            ?: return null
        val availableUnits = when (asset) {
            AssetId.USDC_BASE -> snapshot.availableUsdcUnits
            AssetId.ETH_BASE -> snapshot.availableEthWei
            AssetId.KAS -> BigInteger.ZERO
        }
        val amountUnits = when (amountInput) {
            is BaseSendAmountInput.Typed ->
                AssetAmount.parse(asset, amountInput.text)?.units?.takeIf { it > BigInteger.ZERO }
                    ?: BigInteger.ONE
            is BaseSendAmountInput.Exact ->
                amountInput.amount.units.takeIf { it > BigInteger.ZERO } ?: BigInteger.ONE
            is BaseSendAmountInput.Max -> when (asset) {
                AssetId.USDC_BASE -> snapshot.availableUsdcUnits.takeIf { it > BigInteger.ZERO } ?: BigInteger.ONE
                AssetId.ETH_BASE -> BigInteger.ONE
                AssetId.KAS -> BigInteger.ONE
            }
        }
        return BaseFeeQuoteRequest(
            asset = asset,
            toAddress = target,
            amountUnits = amountUnits,
            exceedsAvailable = amountUnits > availableUnits
        )
    }

    fun evaluateScreenState(
        asset: AssetId,
        toText: String,
        ownAddress: String?,
        amountInput: BaseSendAmountInput,
        snapshot: BaseWalletSnapshot,
        feeQuote: BaseFeeQuote?,
        prices: PriceSnapshot?,
        usdcReferenceQuote: BaseFeeQuote?,
        nowMs: Long,
        feeQuoteFailed: Boolean = false,
        sending: Boolean = false,
        reviewOpen: Boolean = false
    ): BaseSendScreenEvaluation {
        requireBaseAsset(asset)
        val recipientValidation = validateBaseRecipient(toText, ownAddress)
        val effectiveUsdcQuote = usdcReferenceQuote ?: if (asset == AssetId.USDC_BASE) feeQuote else null
        val evaluation = BaseSendModel.evaluate(
            asset = asset,
            amountInput = amountInput,
            ethBalance = snapshot.availableEth,
            usdcBalance = snapshot.availableUsdc,
            feeQuote = feeQuote,
            prices = prices,
            usdcFeeQuote = effectiveUsdcQuote,
            sendKind = BaseSendKind.SEND,
            nowMs = nowMs
        )

        val displayedAmountText = when (amountInput) {
            is BaseSendAmountInput.Typed -> amountInput.text
            is BaseSendAmountInput.Exact -> formatMaxAmountForInput(amountInput.amount)
            is BaseSendAmountInput.Max -> evaluation.amountToSend?.let(::formatMaxAmountForInput).orEmpty()
        }

        val availableText = when (asset) {
            AssetId.USDC_BASE -> BaseWalletUiLogic.formatUsdcAmount(snapshot.availableUsdc)
            AssetId.ETH_BASE -> BaseWalletUiLogic.formatEthAmount(snapshot.availableEth)
            AssetId.KAS -> throw IllegalArgumentException("Unsupported Base asset: ${asset.wireId}")
        }
        val amountSubline = if (evaluation.amountUsdText != null) {
            "${evaluation.amountUsdText}${BaseWalletUiLogic.MIDDLE_DOT_SEP}you have $availableText"
        } else {
            "you have $availableText"
        }

        val likelyUsd = evaluation.feeLikelyUsdText
        val networkFeeText = when {
            likelyUsd != null && likelyUsd.startsWith("<") -> likelyUsd
            likelyUsd != null -> "about $likelyUsd"
            evaluation.feeLikelyEth != null ->
                "about ${BaseWalletUiLogic.formatEthCeilingPlain(evaluation.feeLikelyEth.units)} ETH"
            feeQuoteFailed -> "Unavailable"
            else -> "Checking\u2026"
        }

        val ethBalanceText = BaseWalletUiLogic.formatEthAmount(evaluation.ethForFeesBalance)
        val ethForFeesText = if (evaluation.ethForFeesUsdText != null) {
            "$ethBalanceText${BaseWalletUiLogic.MIDDLE_DOT_SEP}${evaluation.ethForFeesUsdText}"
        } else {
            ethBalanceText
        }

        val paymentsLeft = usdcPaymentsLeft(evaluation.ethForFeesBalance, effectiveUsdcQuote)
        val lowEthBody = if (evaluation.lowEthWarning) lowEthWarningBody(paymentsLeft) else null
        val showHowToGetEth = evaluation.showHowToGetEth || evaluation.lowEthWarning

        val hideBlankSmallBlock = evaluation.blockReason == BaseSendBlockReason.AMOUNT_TOO_SMALL &&
            amountInput is BaseSendAmountInput.Typed &&
            amountInput.text.isBlank()
        val shownBlockText = when {
            hideBlankSmallBlock -> null
            evaluation.blockReason == BaseSendBlockReason.NO_FEE_QUOTE && feeQuoteFailed -> QUOTE_ERROR_MESSAGE
            else -> blockText(evaluation)
        }
        val blockIsError = shownBlockText != null &&
            !(evaluation.blockReason == BaseSendBlockReason.NO_FEE_QUOTE && !feeQuoteFailed)
        val blockIsHighFee = evaluation.blockReason == BaseSendBlockReason.FEES_TOO_HIGH

        val reviewEnabled = !sending &&
            !reviewOpen &&
            evaluation.canSend &&
            recipientValidation is BaseRecipientValidation.Ok

        return BaseSendScreenEvaluation(
            evaluation = evaluation,
            uiState = BaseSendUiState(
                toText = toText,
                recipientError = recipientValidation.errorMessage,
                amountText = displayedAmountText,
                isMaxSelected = amountInput is BaseSendAmountInput.Max,
                assetSymbol = asset.symbol,
                amountSubline = amountSubline,
                networkFeeText = networkFeeText,
                ethForFeesText = ethForFeesText,
                lowEthWarning = evaluation.lowEthWarning,
                lowEthBody = lowEthBody,
                showHowToGetEth = showHowToGetEth,
                blockText = shownBlockText,
                blockIsError = blockIsError,
                blockIsHighFee = blockIsHighFee,
                reviewEnabled = reviewEnabled
            )
        )
    }

    fun buildReviewState(
        asset: AssetId,
        recipientAddress: String,
        amountInput: BaseSendAmountInput,
        fallbackAmount: AssetAmount,
        snapshot: BaseWalletSnapshot,
        feeQuote: BaseFeeQuote?,
        prices: PriceSnapshot?,
        usdcReferenceQuote: BaseFeeQuote?,
        nowMs: Long,
        quoting: Boolean = false,
        sending: Boolean = false,
        quoteErrorText: String? = null,
        failureText: String? = null,
        terminalFailure: Boolean = false
    ): BaseReviewEvaluation {
        requireBaseAsset(asset)
        require(fallbackAmount.asset == asset) {
            "Expected ${asset.wireId} fallback amount, got ${fallbackAmount.asset.wireId}"
        }
        val checksumRecipient = Eip55.normalize(recipientAddress.trim()) ?: recipientAddress.trim()
        val effectiveUsdcQuote = usdcReferenceQuote ?: if (asset == AssetId.USDC_BASE) feeQuote else null
        val evaluation = BaseSendModel.evaluate(
            asset = asset,
            amountInput = amountInput,
            ethBalance = snapshot.availableEth,
            usdcBalance = snapshot.availableUsdc,
            feeQuote = feeQuote,
            prices = prices,
            usdcFeeQuote = effectiveUsdcQuote,
            sendKind = BaseSendKind.SEND,
            nowMs = nowMs
        )

        val displayAmount = if (quoting) {
            fallbackAmount
        } else {
            evaluation.amountToSend?.takeIf { it.isPositive } ?: fallbackAmount
        }
        val amountText = formatExactReviewAmount(displayAmount)
        val amountUsdText = if (prices != null && prices.isFreshFor(asset, nowMs)) {
            if (quoting) {
                BaseWalletUiLogic.formatFreshUsd(displayAmount, prices, nowMs)
            } else {
                evaluation.amountUsdText
            }
        } else {
            null
        }

        val feeCeilingText = if (quoting) {
            null
        } else {
            evaluation.feeCeilingEth?.let { ceiling ->
                val ethPart = "${BaseWalletUiLogic.formatEthCeilingPlain(ceiling.units)} ETH"
                val usdPart = evaluation.feeCeilingUsdText
                if (usdPart != null) "$ethPart${BaseWalletUiLogic.MIDDLE_DOT_SEP}$usdPart" else ethPart
            }
        }

        val totalText = if (quoting || asset != AssetId.ETH_BASE) {
            null
        } else {
            val sendAmount = evaluation.amountToSend
            val feeCeiling = evaluation.feeCeilingEth
            if (sendAmount != null && feeCeiling != null) {
                val totalEth = sendAmount + feeCeiling
                val ethPart = "${BaseWalletUiLogic.formatEthCeilingPlain(totalEth.units)} ETH"
                val usdPart = prices?.let { BaseWalletUiLogic.formatFreshUsd(totalEth, it, nowMs) }
                if (usdPart != null) "$ethPart${BaseWalletUiLogic.MIDDLE_DOT_SEP}$usdPart" else ethPart
            } else {
                null
            }
        }

        val reviewBlockText = when {
            quoting -> null
            terminalFailure -> null
            quoteErrorText != null -> quoteErrorText
            !evaluation.canSend -> blockText(evaluation)
            else -> null
        }

        val canRetryQuote = !quoting &&
            !sending &&
            !terminalFailure &&
            (quoteErrorText != null ||
                evaluation.blockReason == BaseSendBlockReason.NO_FEE_QUOTE ||
                evaluation.blockReason == BaseSendBlockReason.FEES_TOO_HIGH ||
                evaluation.blockReason == BaseSendBlockReason.INSUFFICIENT_ETH_FOR_FEE ||
                evaluation.blockReason == BaseSendBlockReason.INSUFFICIENT_BALANCE)

        val confirmEnabled = !quoting &&
            !sending &&
            !terminalFailure &&
            quoteErrorText == null &&
            evaluation.canSend &&
            evaluation.amountToSend != null

        return BaseReviewEvaluation(
            evaluation = evaluation,
            uiState = BaseReviewUiState(
                assetLabel = BaseWalletUiLogic.coinLabel(asset),
                amountText = amountText,
                amountUsdText = amountUsdText,
                recipientAddress = checksumRecipient,
                feeCeilingText = feeCeilingText,
                totalText = totalText,
                quoting = quoting,
                sending = sending,
                blockText = reviewBlockText,
                failureText = failureText,
                terminalFailure = terminalFailure,
                canRetryQuote = canRetryQuote,
                confirmEnabled = confirmEnabled
            )
        )
    }

    fun formatExactReviewAmount(amount: AssetAmount): String = when (amount.asset) {
        AssetId.USDC_BASE -> "${amount.toPlainDecimal(minFractionDigits = 2)} USDC"
        AssetId.ETH_BASE -> "${amount.toPlainDecimal(minFractionDigits = 0)} ETH"
        AssetId.KAS -> throw IllegalArgumentException("Unsupported Base asset: ${amount.asset.wireId}")
    }

    private fun formatMaxAmountForInput(amount: AssetAmount): String = when (amount.asset) {
        AssetId.USDC_BASE -> amount.toPlainDecimal(minFractionDigits = 2)
        AssetId.ETH_BASE -> {
            val rounded = BaseWalletUiLogic.formatEthPlain(amount.units)
            if (amount.isPositive && rounded == "0") amount.toPlainDecimal(minFractionDigits = 0) else rounded
        }
        AssetId.KAS -> throw IllegalArgumentException("Unsupported Base asset: ${amount.asset.wireId}")
    }

    private fun normalizeDigitOrSeparator(c: Char): Char = when (c) {
        ',', '\u066B' -> '.'
        in '\u0660'..'\u0669' -> ('0'.code + (c.code - 0x0660)).toChar()
        in '\u06F0'..'\u06F9' -> ('0'.code + (c.code - 0x06F0)).toChar()
        else -> c
    }

    private fun requireBaseAsset(asset: AssetId) {
        require(asset == AssetId.USDC_BASE || asset == AssetId.ETH_BASE) {
            "BaseSendUiLogic only supports USDC_BASE and ETH_BASE, got ${asset.wireId}"
        }
    }
}
