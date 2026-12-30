package app.kyrn.shell

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import app.kyrn.R
import app.kyrn.base.BaseFeeModel
import app.kyrn.base.BaseFeeQuote
import app.kyrn.base.BasePaymentRecord
import app.kyrn.base.BasePaymentStatus
import app.kyrn.base.BaseSendAmountInput
import app.kyrn.base.BaseSendBlockReason
import app.kyrn.base.BaseSendEvaluation
import app.kyrn.base.BaseSendFailureReason
import app.kyrn.base.BaseSendKind
import app.kyrn.base.BaseSendModel
import app.kyrn.base.BaseSendOutcome
import app.kyrn.base.BaseWalletEngine
import app.kyrn.base.BaseWalletRuntime
import app.kyrn.base.BaseWalletSnapshot
import app.kyrn.base.PriceClient
import app.kyrn.feed.FeedAccount
import app.kyrn.feed.FeedNetwork
import app.kyrn.kaspa.CurrentKaspaTipSender
import app.kyrn.kaspa.KaspaPreferenceManager
import app.kyrn.kaspa.KaspaTipRequest
import app.kyrn.kaspa.KaspaTipSheetModel
import app.kyrn.kaspa.KaspaWalletEngine
import app.kyrn.kaspa.KaspaWalletRuntime
import app.kyrn.kaspa.KaspaWalletUiModel
import app.kyrn.kaspa.SendOutcome
import app.kyrn.kaspa.TipIssue
import app.kyrn.kaspa.core.KaspaAddress
import app.kyrn.kaspa.core.KaspaUnit
import app.kyrn.ui.kit.SheetHost
import app.kyrn.ui.screens.tip.TipActions
import app.kyrn.ui.screens.tip.TipKind
import app.kyrn.ui.screens.tip.TipSheet
import app.kyrn.ui.screens.tip.TipUiState
import app.kyrn.ui.screens.wallet.OfflineNote
import app.kyrn.ui.screens.wallet.ReceiveNetwork
import app.kyrn.wallet.AssetAmount
import app.kyrn.wallet.AssetId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.math.BigInteger

private data class TipBaseQuotedFee(
    val asset: AssetId,
    val toAddress: String,
    val quote: BaseFeeQuote
)

internal data class BaseWalletHandle(
    val engine: BaseWalletEngine?,
    val ownBaseAddress: String?,
    val loaded: Boolean,
    val snapshot: BaseWalletSnapshot?,
    val available: Boolean
) {
    val payments: List<BasePaymentRecord>
        get() = if (available) snapshot?.payments.orEmpty() else emptyList()
}

@Composable
internal fun rememberBaseWalletHandle(): BaseWalletHandle {
    val context = LocalContext.current
    val account by FeedAccount.state.collectAsState()
    var baseEngine by remember(account.publicKeyHex) { mutableStateOf<BaseWalletEngine?>(null) }
    var ownBaseAddress by remember(account.publicKeyHex) { mutableStateOf<String?>(null) }
    var loaded by remember(account.publicKeyHex) { mutableStateOf(false) }

    LaunchedEffect(account.publicKeyHex, account.hasAccount, account.walletUnreadable) {
        loaded = false
        val appCtx = context.applicationContext
        val (eng, addr) = withContext(Dispatchers.IO) {
            if (!account.hasAccount || account.walletUnreadable) {
                null to null
            } else {
                val e = BaseWalletRuntime.engine(appCtx)
                val a = BaseWalletRuntime.baseAddress(appCtx)
                if (e != null && a != null && e.state.value.address == null) {
                    e.loadSnapshotFromDisk()
                }
                e to a
            }
        }
        baseEngine = eng
        ownBaseAddress = addr
        loaded = true
    }

    val stateFlow: StateFlow<BaseWalletSnapshot?> = remember(baseEngine) {
        baseEngine?.state ?: MutableStateFlow(null)
    }
    val snapshot by stateFlow.collectAsState()
    val available = baseEngine != null &&
        !ownBaseAddress.isNullOrBlank() &&
        account.hasAccount &&
        !account.walletUnreadable

    return BaseWalletHandle(
        engine = baseEngine,
        ownBaseAddress = ownBaseAddress,
        loaded = loaded,
        snapshot = snapshot,
        available = available
    )
}

@Composable
internal fun rememberBasePayments(): List<BasePaymentRecord> = rememberBaseWalletHandle().payments

internal suspend fun executeBaseTipSend(
    appContext: Context,
    engine: BaseWalletEngine,
    priceClient: PriceClient,
    toAddress: String,
    amount: AssetAmount,
    recipientPubkey: String,
    postId: String?,
    expectedAccountPubkey: String,
    sendKind: BaseSendKind = BaseSendKind.TIP,
    fallbackUsdcReferenceQuote: BaseFeeQuote? = null,
    requireUsdcReferenceForEth: Boolean = false,
    onFreshQuote: ((feeQuote: BaseFeeQuote, usdcRefQuote: BaseFeeQuote?) -> Unit)? = null,
    verifyRecipientBeforeSend: (() -> Boolean)? = null,
    onQuoteFailed: (String) -> Unit,
    onBlocked: (String, BaseSendEvaluation) -> Unit,
    onUnavailable: (String) -> Unit,
    onOutcome: (BaseTipOutcomeDecision) -> Unit
) {
    require(sendKind == BaseSendKind.TIP || sendKind == BaseSendKind.CHAT_PAY) { "Tip or chat pay only" }
    val isChatPay = sendKind == BaseSendKind.CHAT_PAY
    val sendPostId = if (isChatPay) null else postId
    val sendAsset = amount.asset
    val (freshQuoteRes, freshRefQuote) = withContext(Dispatchers.IO) {
        val q = engine.quoteFee(sendAsset, toAddress, amount.units)
        val r = if (sendAsset == AssetId.ETH_BASE) {
            engine.quoteUsdcReferenceFee().getOrNull() ?: fallbackUsdcReferenceQuote
        } else {
            null
        }
        q to r
    }
    val freshQuote = freshQuoteRes.getOrNull()
    if (freshQuote == null || (requireUsdcReferenceForEth && sendAsset == AssetId.ETH_BASE && freshRefQuote == null)) {
        onQuoteFailed(BaseSendUiLogic.QUOTE_ERROR_MESSAGE)
        return
    }
    onFreshQuote?.invoke(freshQuote, freshRefQuote)

    val latestSnap = engine.state.value
    val latestPrices = priceClient.prices.value
    val freshEval = BaseSendModel.evaluate(
        asset = sendAsset,
        amountInput = BaseSendAmountInput.Exact(amount),
        ethBalance = latestSnap.availableEth,
        usdcBalance = latestSnap.availableUsdc,
        feeQuote = freshQuote,
        prices = latestPrices,
        usdcFeeQuote = if (sendAsset == AssetId.ETH_BASE) freshRefQuote else freshQuote,
        sendKind = sendKind,
        nowMs = System.currentTimeMillis()
    )
    if (!freshEval.canSend) {
        val blockMsg = BaseSendUiLogic.blockText(freshEval)
            ?: BaseSendUiLogic.QUOTE_ERROR_MESSAGE
        onBlocked(blockMsg, freshEval)
        return
    }
    if (verifyRecipientBeforeSend != null && !verifyRecipientBeforeSend()) {
        return
    }
    val activePubNow = FeedAccount.state.value.publicKeyHex?.trim()?.lowercase()
    if (BaseWalletRuntime.isWiping() || activePubNow != expectedAccountPubkey) {
        onUnavailable(BaseWalletUiLogic.defaultFailureText(BaseSendFailureReason.WIPED))
        return
    }
    val chatWriteGeneration = BaseChatPaymentStore.writeGeneration()

    val outcome = withContext(Dispatchers.IO) {
        engine.sendPayment(
            toAddress = toAddress,
            amount = amount,
            kind = sendKind,
            peerPubkey = recipientPubkey.takeIf { it.isNotBlank() },
            postId = sendPostId
        )
    }

    if (isChatPay) {
        val chatDecision = BaseChatPayLogic.decideOutcome(outcome)
        val record = BaseChatPayLogic.recordToStore(outcome)
        val activeAfterSend = FeedAccount.state.value.publicKeyHex?.trim()?.lowercase()
        if (BaseWalletRuntime.isWiping() || activeAfterSend != expectedAccountPubkey) {
            onUnavailable(BaseWalletUiLogic.defaultFailureText(BaseSendFailureReason.WIPED))
            return
        }
        if (record != null) {
            withContext(Dispatchers.IO) {
                BaseChatPaymentController.recordOutgoingAndNotify(
                    context = appContext,
                    peerPubkey = recipientPubkey,
                    record = record,
                    ownerPubkey = expectedAccountPubkey,
                    payments = engine.state.value.payments,
                    expectedGeneration = chatWriteGeneration
                )
            }
        }
        onOutcome(chatDecision)
        return
    }

    val decision = TipAssetLogic.decideBaseTipOutcome(outcome)

    if (decision.publishReceipt) {
        val txHash = when (outcome) {
            is BaseSendOutcome.Confirmed -> outcome.record.txHash
            is BaseSendOutcome.Pending -> outcome.record.txHash
            is BaseSendOutcome.Checking,
            is BaseSendOutcome.Failed -> null
        }
        if (txHash != null) {
            withContext(Dispatchers.IO) {
                FeedNetwork.recordBaseTipSent(
                    context = appContext,
                    postId = postId,
                    recipientPubkey = recipientPubkey,
                    asset = sendAsset,
                    txHash = txHash,
                    recipientBaseAddress = toAddress,
                    amountUnits = amount.units,
                    expectedAccountPubkey = expectedAccountPubkey
                )
            }
        }
    }

    if (decision.saveRemembered) {
        val pubAfterSend = FeedAccount.state.value.publicKeyHex?.trim()?.lowercase()
        if (!BaseWalletRuntime.isWiping() && pubAfterSend == expectedAccountPubkey) {
            KaspaPreferenceManager.saveRememberedTip(appContext, amount)
        }
    }

    onOutcome(decision)
}

@Composable
fun ShellTipSheetOverlay() {
    val context = LocalContext.current
    val request = ShellTipSheet.active
    val engine = remember(context) { KaspaWalletRuntime.engine(context) }
    val wallet by engine.state.collectAsState()
    val account by FeedAccount.state.collectAsState()
    val profiles by FeedNetwork.profiles.collectAsState()
    val rememberedDefault by KaspaPreferenceManager.defaultAmountFlow.collectAsState()
    val rememberedLastAsset by KaspaPreferenceManager.lastTipAssetFlow.collectAsState()
    val rememberedUsdcUnits by KaspaPreferenceManager.defaultUsdcAmountFlow.collectAsState()
    val rememberedEthWei by KaspaPreferenceManager.defaultEthAmountFlow.collectAsState()
    val globalSending by WalletSendScope.isSending.collectAsState()
    val inFlightTipPostIds by WalletSendScope.inFlightTipPostIds.collectAsState()
    val online = rememberIsOnline()
    val nearbyRadioState by NearbyRadio.state.collectAsState()
    val nearbyGateway = rememberNearbyGateway(active = !online && nearbyRadioState.isReady)

    val baseWallet = rememberBaseWalletHandle()
    val baseEngine = baseWallet.engine
    val ownBaseAddress = baseWallet.ownBaseAddress
    val baseEngineLoaded = baseWallet.loaded
    val baseSnapshotState = baseWallet.snapshot
    val baseSnapshot = baseSnapshotState ?: BaseWalletSnapshot()
    val baseAvailable = baseWallet.available

    val priceClient = remember(context, account.publicKeyHex) { BaseWalletRuntime.priceClient(context) }
    val prices by priceClient.prices.collectAsState()

    var showReceive by remember { mutableStateOf(false) }
    var receiveNetwork by remember { mutableStateOf(ReceiveNetwork.BASE) }

    var localSending by remember(request) { mutableStateOf(false) }
    val sending = localSending || globalSending
    fun isCurrentlySending(): Boolean = localSending || WalletSendScope.isSending.value

    var usdcRefFeeQuote by remember(account.publicKeyHex, baseEngine) { mutableStateOf<BaseFeeQuote?>(null) }
    var usdcRefQuoteSeq by remember { mutableLongStateOf(0L) }
    var baseQuotedFee by remember(request, account.publicKeyHex, baseEngine) { mutableStateOf<TipBaseQuotedFee?>(null) }
    var baseFeeQuoteFailed by remember(request, account.publicKeyHex, baseEngine) { mutableStateOf(false) }
    var baseFeeQuoteSeq by remember { mutableLongStateOf(0L) }
    var baseFailureText by remember(request) { mutableStateOf<String?>(null) }

    LaunchedEffect(request, baseEngine, ownBaseAddress, priceClient) {
        if (request != null) {
            launch {
                if (request.recipientPubkey.isNotBlank()) {
                    runCatching {
                        FeedNetwork.fetchLatestProfile(context, request.recipientPubkey, timeoutMs = 2_500L)
                    }
                }
            }
            launch {
                engine.refresh(forceFeeFetch = true)
            }
            launch {
                withContext(Dispatchers.IO) {
                    priceClient.loadCached()
                    priceClient.refresh(force = false)
                }
            }
            val eng = baseEngine
            if (eng != null && !ownBaseAddress.isNullOrBlank()) {
                launch {
                    withContext(Dispatchers.IO) {
                        eng.refresh(force = false)
                    }
                }
                launch {
                    val reqId = ++usdcRefQuoteSeq
                    val res = withContext(Dispatchers.IO) { eng.quoteUsdcReferenceFee() }
                    if (reqId == usdcRefQuoteSeq) {
                        res.getOrNull()?.let { usdcRefFeeQuote = it }
                    }
                }
            }
        }
    }

    val liveProfile = remember(request, profiles) {
        val req = request ?: return@remember null
        val normPub = req.recipientPubkey.trim().lowercase()
        if (normPub.isEmpty()) null else profiles[normPub]
    }
    val chatPayOptions = remember(request, liveProfile, baseAvailable, online) {
        val req = request
        if (req == null || req.kind != TipKind.SEND_IN_CHAT) {
            emptyList()
        } else {
            val kas = if (liveProfile != null) {
                liveProfile.kaspaAddress?.takeIf { KaspaAddress.isValid(it) }
            } else {
                req.kaspaAddress?.takeIf { KaspaAddress.isValid(it) }
            }
            val base = if (liveProfile != null) {
                TipAssetLogic.eligibleBaseAddress(liveProfile)
            } else {
                TipAssetLogic.normalizeEligibleBaseAddress(req.baseAddress)
            }
            BaseChatPayLogic.chatPayAssets(
                peerKaspaAddress = kas,
                peerBaseAddress = base,
                hasBaseWallet = baseAvailable,
                online = online
            )
        }
    }
    val liveEligibleSet = remember(request, liveProfile, chatPayOptions) {
        val req = request ?: return@remember emptySet()
        if (req.kind == TipKind.SEND_IN_CHAT) {
            chatPayOptions.map { it.asset }.toSet()
        } else if (liveProfile != null) {
            TipAssetLogic.tipEligibility(liveProfile)
        } else {
            req.eligibleAssets
        }
    }
    val eligibleAssets = remember(liveEligibleSet) {
        TipAssetLogic.ASSET_ORDER.filter { it in liveEligibleSet }
    }
    val liveKaspaAddress = remember(request, liveProfile) {
        val req = request ?: return@remember null
        if (liveProfile != null) {
            if (req.kind == TipKind.SEND_IN_CHAT) {
                liveProfile.kaspaAddress?.takeIf { KaspaAddress.isValid(it) }
            } else {
                TipAssetLogic.eligibleKaspaAddress(liveProfile)
            }
        } else {
            req.kaspaAddress?.takeIf { KaspaAddress.isValid(it) }
        }
    }
    val liveBaseAddress = remember(request, liveProfile) {
        val req = request ?: return@remember null
        if (liveProfile != null) {
            TipAssetLogic.eligibleBaseAddress(liveProfile)
        } else {
            TipAssetLogic.normalizeEligibleBaseAddress(req.baseAddress)
        }
    }

    val kasSpendableSompi = remember(wallet.spendableUtxos) {
        wallet.spendableUtxos.sumOf { it.utxoEntry.amount }
    }

    var manualSelectedAsset by remember(request) { mutableStateOf<AssetId?>(null) }
    val defaultAsset = remember(
        request,
        liveEligibleSet,
        rememberedLastAsset,
        kasSpendableSompi,
        baseAvailable,
        online,
        baseSnapshotState,
        usdcRefFeeQuote
    ) {
        val req = request ?: return@remember AssetId.USDC_BASE
        val baseUsable = baseAvailable && (req.kind != TipKind.SEND_IN_CHAT || online)
        val eligibleForDefault = if (baseUsable) {
            liveEligibleSet
        } else {
            liveEligibleSet.filter { it == AssetId.KAS }.toSet().ifEmpty { liveEligibleSet }
        }
        TipAssetLogic.defaultTipAsset(
            recipientAssets = eligibleForDefault,
            rememberedAsset = if (req.kind == TipKind.TIP) rememberedLastAsset else null
        ) { asset ->
            TipAssetLogic.senderHasBalance(
                asset = asset,
                kasSpendableSompi = kasSpendableSompi,
                baseSnapshot = if (baseUsable) baseSnapshotState else null,
                usdcReferenceQuote = usdcRefFeeQuote
            )
        } ?: AssetId.USDC_BASE
    }
    val selectedAsset = remember(request, manualSelectedAsset, liveEligibleSet, defaultAsset, baseEngineLoaded, baseAvailable, online) {
        val req = request ?: return@remember AssetId.USDC_BASE
        if (req.kind == TipKind.SEND_IN_CHAT) {
            val picked = manualSelectedAsset
            when {
                picked != null && picked in liveEligibleSet && (picked == AssetId.KAS || (baseAvailable && online)) -> picked
                (!online || (baseEngineLoaded && !baseAvailable)) && AssetId.KAS in liveEligibleSet -> AssetId.KAS
                else -> defaultAsset
            }
        } else {
            val picked = manualSelectedAsset
            when {
                picked != null && picked in liveEligibleSet && (picked == AssetId.KAS || baseAvailable) -> picked
                baseEngineLoaded && !baseAvailable && AssetId.KAS in liveEligibleSet -> AssetId.KAS
                else -> defaultAsset
            }
        }
    }

    val kasAddressRemoved = request != null && liveProfile != null && liveKaspaAddress == null
    val kasAddressChanged = request != null && liveKaspaAddress != null &&
        !request.kaspaAddress.isNullOrBlank() &&
        !liveKaspaAddress.equals(request.kaspaAddress, ignoreCase = true)
    val baseAddressRemoved = request != null && (request.kind == TipKind.TIP || selectedAsset != AssetId.KAS) &&
        liveProfile != null && liveBaseAddress == null
    val baseAddressChanged = request != null && (request.kind == TipKind.TIP || selectedAsset != AssetId.KAS) &&
        liveBaseAddress != null &&
        !request.baseAddress.isNullOrBlank() &&
        !liveBaseAddress.equals(request.baseAddress, ignoreCase = true)
    val baseSelfAddress = liveBaseAddress != null && ownBaseAddress != null &&
        liveBaseAddress.equals(ownBaseAddress, ignoreCase = true)

    var pickedChipUnits by remember(request, selectedAsset) { mutableStateOf<BigInteger?>(null) }
    var customAmountOpen by remember(request, selectedAsset) { mutableStateOf(false) }
    var customAmountText by remember(request, selectedAsset) { mutableStateOf("") }

    val nowMs = System.currentTimeMillis()
    val applyTipFloorToRemembered = request?.kind != TipKind.SEND_IN_CHAT
    val rememberedForSelected = remember(selectedAsset, rememberedDefault, rememberedUsdcUnits, rememberedEthWei, applyTipFloorToRemembered) {
        when (selectedAsset) {
            AssetId.KAS -> rememberedDefault.takeIf { it > 0L }?.let {
                AssetAmount(AssetId.KAS, BigInteger.valueOf(it))
            }
            AssetId.USDC_BASE -> rememberedUsdcUnits
                ?.takeIf { it > BigInteger.ZERO && (!applyTipFloorToRemembered || app.kyrn.base.BaseConstants.meetsTipFloor(AssetId.USDC_BASE, it)) }
                ?.let { AssetAmount(AssetId.USDC_BASE, it) }
            AssetId.ETH_BASE -> rememberedEthWei
                ?.takeIf { it > BigInteger.ZERO && (!applyTipFloorToRemembered || app.kyrn.base.BaseConstants.meetsTipFloor(AssetId.ETH_BASE, it)) }
                ?.let { AssetAmount(AssetId.ETH_BASE, it) }
        }
    }
    val rememberedForChips = if (request?.kind == TipKind.SEND_IN_CHAT) null else rememberedForSelected
    val chips = remember(request, selectedAsset, rememberedForChips, prices) {
        if (request == null) {
            emptyList()
        } else {
            TipAssetLogic.tipChips(
                asset = selectedAsset,
                remembered = rememberedForChips,
                prices = prices,
                nowMs = System.currentTimeMillis()
            )
        }
    }
    val selectedChipIndex = remember(request, selectedAsset, chips, pickedChipUnits, customAmountOpen) {
        if (request == null || customAmountOpen || chips.isEmpty()) {
            null
        } else {
            val manualIdx = pickedChipUnits?.let { units ->
                chips.indexOfFirst { it.amount.units == units }.takeIf { it >= 0 }
            }
            val initialKasIdx = if (manualIdx == null &&
                selectedAsset == AssetId.KAS &&
                request.initialAmountSompi != null &&
                request.initialAmountSompi > 0L
            ) {
                chips.indexOfFirst { it.amount.units == BigInteger.valueOf(request.initialAmountSompi) }
                    .takeIf { it >= 0 }
            } else {
                null
            }
            manualIdx
                ?: initialKasIdx
                ?: chips.indexOfFirst { it.isRemembered }.takeIf { it >= 0 }
                ?: if (chips.size > 1) 1 else 0
        }
    }

    val ethReserveForValidation = remember(usdcRefFeeQuote) {
        AssetAmount(
            AssetId.ETH_BASE,
            BaseFeeModel.ethFeeReserveWei(usdcRefFeeQuote?.feeCeilingWei ?: BigInteger.ZERO)
        )
    }
    val customValidation = remember(
        request,
        customAmountOpen,
        customAmountText,
        selectedAsset,
        kasSpendableSompi,
        baseSnapshot.availableUsdcUnits,
        baseSnapshot.availableEthWei,
        ethReserveForValidation
    ) {
        if (!customAmountOpen || customAmountText.isBlank()) {
            null
        } else {
            val available = when (selectedAsset) {
                AssetId.KAS -> AssetAmount(AssetId.KAS, BigInteger.valueOf(kasSpendableSompi.coerceAtLeast(0L)))
                AssetId.USDC_BASE -> baseSnapshot.availableUsdc
                AssetId.ETH_BASE -> baseSnapshot.availableEth
            }
            TipAssetLogic.validateCustomTipAmount(
                text = customAmountText,
                asset = selectedAsset,
                available = available,
                ethReserve = if (selectedAsset == AssetId.ETH_BASE) ethReserveForValidation else null,
                applyTipFloor = request?.kind != TipKind.SEND_IN_CHAT
            )
        }
    }

    val kasSelectedAmountText = remember(
        request,
        selectedAsset,
        customAmountOpen,
        customAmountText,
        chips,
        selectedChipIndex
    ) {
        when {
            request == null -> "1"
            selectedAsset != AssetId.KAS -> ""
            customAmountOpen -> customAmountText
            else -> selectedChipIndex?.let { chips.getOrNull(it)?.amount?.toPlainDecimal() }
                ?: request.initialAmountSompi?.takeIf { it > 0L }?.let(KaspaUnit::plain)
                ?: KaspaUnit.plain(KaspaTipSheetModel.initialSelectedAmount(rememberedDefault))
        }
    }
    val parsedKasAmount = remember(kasSelectedAmountText) {
        KaspaUnit.sompiFromUserText(kasSelectedAmountText)
    }
    val kasEvaluation = remember(wallet.spendableUtxos, parsedKasAmount, wallet.feeRateSompiPerGram, liveKaspaAddress) {
        KaspaTipSheetModel.evaluate(
            spendableUtxos = wallet.spendableUtxos,
            amountSompi = parsedKasAmount,
            feeRateSompiPerGram = wallet.feeRateSompiPerGram,
            recipientAddress = liveKaspaAddress
        )
    }

    val activeBaseAmount = remember(
        request,
        selectedAsset,
        customAmountOpen,
        customValidation,
        chips,
        selectedChipIndex
    ) {
        if (request == null || selectedAsset == AssetId.KAS) {
            null
        } else if (customAmountOpen) {
            customValidation?.amountOrNull
        } else {
            selectedChipIndex?.let { chips.getOrNull(it)?.amount }
        }
    }
    val baseEvalInputAmount = remember(
        request,
        selectedAsset,
        customAmountOpen,
        customAmountText,
        customValidation,
        activeBaseAmount
    ) {
        if (request == null || selectedAsset == AssetId.KAS) {
            null
        } else if (activeBaseAmount != null) {
            activeBaseAmount
        } else if (customAmountOpen && customValidation?.errorOrNull == TipAssetLogic.MORE_THAN_YOU_HAVE_MESSAGE) {
            AssetAmount.parse(selectedAsset, customAmountText.trim())?.takeIf { it.isPositive }
        } else {
            null
        }
    }

    LaunchedEffect(
        request,
        baseEngine,
        baseAvailable,
        selectedAsset,
        liveBaseAddress,
        baseSelfAddress,
        baseEvalInputAmount?.units,
        baseSnapshot.availableUsdcUnits,
        baseSnapshot.availableEthWei
    ) {
        val req = request
        val eng = baseEngine
        val dest = liveBaseAddress
        val quotedAsset = selectedAsset
        if (req == null ||
            quotedAsset == AssetId.KAS ||
            eng == null ||
            !baseAvailable ||
            dest == null ||
            baseSelfAddress
        ) {
            return@LaunchedEffect
        }
        val reqId = ++baseFeeQuoteSeq
        baseFeeQuoteFailed = false
        delay(BaseSendUiLogic.FEE_QUOTE_DEBOUNCE_MS)
        if (reqId != baseFeeQuoteSeq) return@LaunchedEffect
        val targetUnits = baseEvalInputAmount?.units?.takeIf { it > BigInteger.ZERO } ?: BigInteger.ONE
        val availableUnits = when (quotedAsset) {
            AssetId.USDC_BASE -> baseSnapshot.availableUsdcUnits
            AssetId.ETH_BASE -> baseSnapshot.availableEthWei
            AssetId.KAS -> BigInteger.ZERO
        }
        val exceedsAvailable = targetUnits > availableUnits
        val cachedRef = usdcRefFeeQuote
        val (quoteRes, fallbackRef) = withContext(Dispatchers.IO) {
            val primary = eng.quoteFee(quotedAsset, dest, targetUnits)
            val resolved = if (primary.isSuccess || !exceedsAvailable) {
                primary
            } else if (targetUnits != BigInteger.ONE) {
                eng.quoteFee(quotedAsset, dest, BigInteger.ONE)
            } else {
                primary
            }
            val ref = if (resolved.isFailure && exceedsAvailable && quotedAsset == AssetId.USDC_BASE) {
                cachedRef ?: eng.quoteUsdcReferenceFee().getOrNull()
            } else {
                null
            }
            resolved to ref
        }
        if (reqId == baseFeeQuoteSeq && selectedAsset == quotedAsset) {
            val quote = quoteRes.getOrNull()
            if (quote != null) {
                baseQuotedFee = TipBaseQuotedFee(quotedAsset, dest, quote)
                baseFeeQuoteFailed = false
            } else if (fallbackRef != null) {
                usdcRefFeeQuote = fallbackRef
                baseQuotedFee = TipBaseQuotedFee(quotedAsset, dest, fallbackRef)
                baseFeeQuoteFailed = false
            } else {
                baseQuotedFee = null
                baseFeeQuoteFailed = true
            }
        }
    }

    val matchingBaseFeeQuote = baseQuotedFee
        ?.takeIf { it.asset == selectedAsset && it.toAddress.equals(liveBaseAddress, ignoreCase = true) }
        ?.quote
    val effectiveUsdcQuote = usdcRefFeeQuote ?: if (selectedAsset == AssetId.USDC_BASE) matchingBaseFeeQuote else null
    val baseEvaluation = if (request != null &&
        selectedAsset != AssetId.KAS &&
        baseAvailable
    ) {
        val amountInput = baseEvalInputAmount?.let { BaseSendAmountInput.Exact(it) }
            ?: BaseSendAmountInput.Typed("")
        BaseSendModel.evaluate(
            asset = selectedAsset,
            amountInput = amountInput,
            ethBalance = baseSnapshot.availableEth,
            usdcBalance = baseSnapshot.availableUsdc,
            feeQuote = matchingBaseFeeQuote,
            prices = prices,
            usdcFeeQuote = effectiveUsdcQuote,
            sendKind = if (request.kind == TipKind.SEND_IN_CHAT) BaseSendKind.CHAT_PAY else BaseSendKind.TIP,
            nowMs = nowMs
        )
    } else {
        null
    }

    var highFeeConfirmed by remember(request, kasSelectedAmountText, wallet.feeRateSompiPerGram, kasEvaluation.estimatedFeeSompi, liveKaspaAddress) {
        mutableStateOf(false)
    }
    var addressChangeConfirmed by remember(request, liveKaspaAddress) {
        mutableStateOf(false)
    }
    var baseAddressChangeConfirmed by remember(request, liveBaseAddress) {
        mutableStateOf(false)
    }
    var feeUpdatedNotice by remember(request, kasSelectedAmountText) { mutableStateOf<String?>(null) }

    val smallestSompi = remember(wallet.spendableUtxos, wallet.feeRateSompiPerGram, liveKaspaAddress) {
        val scriptLen = KaspaWalletUiModel.recipientScriptLength(liveKaspaAddress)
        KaspaTipSheetModel.smallestValidTipSompi(wallet.spendableUtxos, wallet.feeRateSompiPerGram, scriptLen)
    }
    var fallbackAddress by remember(account.publicKeyHex) { mutableStateOf<String?>(null) }
    LaunchedEffect(account.publicKeyHex, wallet.address) {
        if (wallet.address != null) {
            fallbackAddress = wallet.address
        } else {
            val appCtx = context.applicationContext
            fallbackAddress = withContext(Dispatchers.IO) { FeedAccount.walletAddress(appCtx) }
        }
    }
    val inAppAddress = wallet.address ?: fallbackAddress

    val queuedMsg = stringResource(R.string.p5_wallet_queued_offline)
    val checkingMsg = stringResource(R.string.p5_wallet_checking_network)
    val feeUpdatedMsg = stringResource(R.string.p5_wallet_fee_updated)
    val inProgressMsg = stringResource(R.string.p5_tip_in_progress_note)
    val addressUnavailableMsg = stringResource(R.string.p5_wallet_address_unavailable)
    val addressUpdatedReconfirmMsg = stringResource(R.string.p5_tip_address_updated_reconfirm)
    val addressRemovedMsg = stringResource(R.string.p5_tip_address_removed)
    val baseAddressRemovedMsg = stringResource(R.string.p5_tip_base_address_removed)
    val baseAddressUpdatedMsg = stringResource(R.string.p5_tip_base_address_updated_reconfirm)
    val notAvailableMsg = stringResource(R.string.p5_wallet_not_available)

    BackHandler(enabled = request != null) {
        if (!isCurrentlySending()) ShellTipSheet.close()
    }

    Box(Modifier.fillMaxSize()) {
        SheetHost(
            visible = request != null,
            onDismiss = { if (!isCurrentlySending()) ShellTipSheet.close() },
            scrimDescription = stringResource(R.string.p5_close),
            dismissible = !sending && !isCurrentlySending()
        ) {
            request?.let { req ->
                val isChatSend = req.kind == TipKind.SEND_IN_CHAT
                val isKas = selectedAsset == AssetId.KAS
                val chatBaseOffline = isChatSend && !isKas && !online
                val destKasAddress = liveKaspaAddress
                val destBaseAddress = liveBaseAddress

                val customInvalid = customAmountOpen && (
                    customAmountText.isBlank() || customValidation is CustomTipValidation.Invalid
                )
                val kasOfflineNote = if (isKas) {
                    WalletHostLogic.offlineNote(
                        online = online,
                        nearbyGateway = nearbyGateway,
                        radioState = nearbyRadioState
                    )
                } else {
                    OfflineNote.NONE
                }
                val canSendKasNow = kasEvaluation.canSend &&
                    !kasAddressRemoved &&
                    destKasAddress != null &&
                    !customInvalid &&
                    !WalletHostLogic.isOfflineBluetoothBlocked(kasOfflineNote) &&
                    !sending
                val kasEnough = kasEvaluation.issue !is TipIssue.NotEnoughKas
                val kasIssueWarning = when {
                    kasAddressRemoved -> addressRemovedMsg
                    kasAddressChanged && !addressChangeConfirmed -> addressUpdatedReconfirmMsg
                    else -> when (val issue = kasEvaluation.issue) {
                        is TipIssue.StorageMassTooSmall ->
                            stringResource(R.string.l2_tip_smallest, KaspaUnit.plain(issue.minimumTipSompi))
                        TipIssue.InvalidAmount ->
                            if (customAmountOpen) null else stringResource(R.string.p5_tip_invalid_amount)
                        else -> feeUpdatedNotice
                    }
                }

                val canSendBaseNow = !isKas &&
                    baseAvailable &&
                    !chatBaseOffline &&
                    !baseAddressRemoved &&
                    !baseSelfAddress &&
                    destBaseAddress != null &&
                    !customInvalid &&
                    activeBaseAmount != null &&
                    baseEvaluation?.canSend == true &&
                    !sending

                val baseWarningText = when {
                    isKas -> null
                    chatBaseOffline -> BaseChatPayLogic.NEEDS_INTERNET_MESSAGE
                    baseAddressRemoved -> baseAddressRemovedMsg
                    baseSelfAddress -> BaseSendUiLogic.OWN_ADDRESS_MESSAGE
                    baseAddressChanged && !baseAddressChangeConfirmed -> baseAddressUpdatedMsg
                    else -> null
                }

                val showBaseAddFunds = !isKas &&
                    baseAvailable &&
                    !baseAddressRemoved &&
                    !baseSelfAddress &&
                    (
                        TipAssetLogic.shouldShowAddFunds(baseEvaluation?.blockReason) ||
                            (customAmountOpen && customValidation?.errorOrNull == TipAssetLogic.MORE_THAN_YOU_HAVE_MESSAGE)
                    )

                val baseBlockText = if (isKas || !baseAvailable || baseWarningText != null) {
                    null
                } else {
                    val hideBecauseCustomInputHandlesIt = customAmountOpen && (
                        customAmountText.isBlank() ||
                            customValidation is CustomTipValidation.Invalid
                    ) && baseEvaluation?.blockReason != BaseSendBlockReason.INSUFFICIENT_ETH_FOR_FEE &&
                        baseEvaluation?.blockReason != BaseSendBlockReason.FEES_TOO_HIGH
                    when {
                        hideBecauseCustomInputHandlesIt -> null
                        baseEvaluation?.blockReason == BaseSendBlockReason.NO_FEE_QUOTE && baseFeeQuoteFailed && matchingBaseFeeQuote == null ->
                            BaseSendUiLogic.QUOTE_ERROR_MESSAGE
                        baseEvaluation != null -> BaseSendUiLogic.blockText(baseEvaluation)
                        else -> null
                    }
                }
                val baseBlockIsError = baseBlockText != null && !(
                    baseEvaluation?.blockReason == BaseSendBlockReason.NO_FEE_QUOTE &&
                        !(baseFeeQuoteFailed && matchingBaseFeeQuote == null)
                )

                val livePriorWarning = req.postId?.let { pid ->
                    TipHostLogic.priorPaymentWarningForPost(
                        postId = pid,
                        payments = wallet.payments,
                        inProgressMessage = inProgressMsg,
                        inFlightTipPostIds = inFlightTipPostIds,
                        basePayments = baseSnapshot.payments
                    )
                } ?: req.priorPaymentWarning

                val confirmLabel = if (isKas) {
                    parsedKasAmount?.takeIf { it > 0L }?.let { sompi ->
                        val amt = AssetAmount(AssetId.KAS, BigInteger.valueOf(sompi))
                        if (isChatSend) {
                            BaseChatPayLogic.sendButtonLabel(amount = amt, prices = prices, nowMs = nowMs)
                        } else {
                            TipAssetLogic.tipButtonLabel(amount = amt, prices = prices, nowMs = nowMs)
                        }
                    }
                } else {
                    baseEvalInputAmount?.let { amt ->
                        if (isChatSend) {
                            BaseChatPayLogic.sendButtonLabel(amount = amt, prices = prices, nowMs = nowMs)
                        } else {
                            TipAssetLogic.tipButtonLabel(amount = amt, prices = prices, nowMs = nowMs)
                        }
                    }
                }

                val feeDisplay = if (isKas) {
                    WalletHostLogic.formatFeeLabel(kasEvaluation.estimatedFeeSompi)
                } else if (!baseAvailable) {
                    notAvailableMsg
                } else {
                    TipAssetLogic.baseNetworkFeeText(
                        evaluation = baseEvaluation,
                        prices = prices,
                        nowMs = nowMs,
                        feeQuoteFailed = baseFeeQuoteFailed && matchingBaseFeeQuote == null
                    )
                }
                val balanceDisplay = if (isKas) {
                    TipAssetLogic.youHaveText(AssetId.KAS, kasEvaluation.availableBalanceSompi, null)
                } else {
                    TipAssetLogic.youHaveText(selectedAsset, 0L, if (baseAvailable) baseSnapshot else null)
                }

                ApplyHideOverlayWindows()
                TipSheet(
                    state = TipUiState(
                        kind = req.kind,
                        name = req.recipientName,
                        pubkey = req.recipientPubkey,
                        avatarUrl = req.avatarUrl,
                        address = destKasAddress?.let { KaspaAddress.shortDisplay(it) } ?: "",
                        subtitle = if (isChatSend) null else TipAssetLogic.recipientGetsLine(liveEligibleSet),
                        eligibleAssets = eligibleAssets,
                        selectedAsset = selectedAsset,
                        baseAvailable = baseAvailable && !(isChatSend && !online),
                        baseDisabledText = if (isChatSend && !online) BaseChatPayLogic.NEEDS_INTERNET_MESSAGE else null,
                        chips = chips,
                        selectedChipIndex = selectedChipIndex,
                        selectedAmount = kasSelectedAmountText,
                        customAmountOpen = customAmountOpen,
                        customAmountText = customAmountText,
                        customAmountError = if (customAmountOpen) customValidation?.errorOrNull else null,
                        fee = feeDisplay,
                        balance = balanceDisplay,
                        smallestTip = if (isKas) KaspaUnit.plain(smallestSompi) else "",
                        enough = if (isKas) kasEnough else true,
                        showAddFunds = showBaseAddFunds,
                        blockText = baseBlockText,
                        blockIsError = baseBlockIsError,
                        failureText = if (isKas) null else baseFailureText,
                        confirmLabel = confirmLabel,
                        firstTipNote = !isChatSend && isKas && req.postId != null && rememberedDefault == 0L,
                        offline = kasOfflineNote,
                        highNetworkFee = isKas && wallet.highNetworkFee,
                        highFeeConfirmed = isKas && highFeeConfirmed,
                        priorPaymentWarning = livePriorWarning,
                        foldedChangeNotice = if (isKas) kasEvaluation.foldedChangeNotice else null,
                        warningText = if (isKas) kasIssueWarning else baseWarningText,
                        sending = sending,
                        canConfirm = if (isKas) canSendKasNow else canSendBaseNow
                    ),
                    on = TipActions(
                        onSelectAsset = { target ->
                            if (isCurrentlySending()) return@TipActions
                            if (isChatSend && target != AssetId.KAS && !online) {
                                ShellToast.show(BaseChatPayLogic.NEEDS_INTERNET_MESSAGE)
                                return@TipActions
                            }
                            if (target != AssetId.KAS && !baseAvailable) {
                                ShellToast.show(notAvailableMsg)
                                return@TipActions
                            }
                            if (target == selectedAsset) return@TipActions
                            if (target in liveEligibleSet) {
                                manualSelectedAsset = target
                                baseFailureText = null
                                feeUpdatedNotice = null
                            }
                        },
                        onPickAmount = {},
                        onPickChip = { chip ->
                            if (!isCurrentlySending()) {
                                manualSelectedAsset = selectedAsset
                                customAmountOpen = false
                                customAmountText = ""
                                pickedChipUnits = chip.amount.units
                                baseFailureText = null
                                feeUpdatedNotice = null
                            }
                        },
                        onToggleCustomAmount = {
                            if (!isCurrentlySending()) {
                                manualSelectedAsset = selectedAsset
                                val opening = !customAmountOpen
                                customAmountOpen = opening
                                if (opening) {
                                    customAmountText = ""
                                }
                                baseFailureText = null
                                feeUpdatedNotice = null
                            }
                        },
                        onCustomAmountChange = { raw ->
                            if (!isCurrentlySending()) {
                                manualSelectedAsset = selectedAsset
                                customAmountText = TipAssetLogic.sanitizeCustomTipInput(raw, selectedAsset)
                                baseFailureText = null
                                feeUpdatedNotice = null
                            }
                        },
                        onConfirm = {
                            if (ShellTipSheet.active !== req || isCurrentlySending()) return@TipActions
                            if (isKas) {
                                if (!canSendKasNow || destKasAddress == null) return@TipActions
                                val normPub = req.recipientPubkey.trim().lowercase()
                                val currentProfile = if (normPub.isNotEmpty()) FeedNetwork.profiles.value[normPub] else null
                                if (currentProfile != null) {
                                    val currentAddr = if (isChatSend) {
                                        currentProfile.kaspaAddress?.takeIf { KaspaAddress.isValid(it) }
                                    } else {
                                        TipAssetLogic.eligibleKaspaAddress(currentProfile)
                                    }
                                    if (currentAddr == null) {
                                        ShellToast.show(addressRemovedMsg)
                                        return@TipActions
                                    }
                                    if (!currentAddr.equals(destKasAddress, ignoreCase = true)) {
                                        addressChangeConfirmed = false
                                        return@TipActions
                                    }
                                }
                                if (kasAddressChanged && !addressChangeConfirmed) {
                                    addressChangeConfirmed = true
                                    return@TipActions
                                }
                                if (wallet.highNetworkFee && !highFeeConfirmed) {
                                    highFeeConfirmed = true
                                    return@TipActions
                                }
                                val amt = parsedKasAmount ?: return@TipActions
                                val appCtx = context.applicationContext
                                val senderOwner = account.publicKeyHex.orEmpty()
                                feeUpdatedNotice = null
                                localSending = true
                                val tipPostId = if (req.kind == TipKind.TIP) req.postId else null
                                val launched = WalletSendScope.tryLaunchExclusiveSend(postId = tipPostId) {
                                    try {
                                        val outcome = engine.sendPayment(
                                            toAddress = destKasAddress,
                                            amountSompi = amt,
                                            recipientName = req.recipientName,
                                            tipPostId = tipPostId,
                                            tipRecipientPubkey = if (req.kind == TipKind.TIP) req.recipientPubkey else null,
                                            expectedFeeSompi = kasEvaluation.estimatedFeeSompi,
                                            allowHighFeeRate = highFeeConfirmed
                                        )
                                        val needsReconfirm = outcome is SendOutcome.Failed && (
                                            outcome.message == KaspaWalletEngine.HIGH_NETWORK_FEE_MESSAGE ||
                                                outcome.message.contains("more than shown", ignoreCase = true)
                                            )
                                        if (needsReconfirm) {
                                            highFeeConfirmed = false
                                            feeUpdatedNotice = feeUpdatedMsg
                                        } else {
                                            when (outcome) {
                                                is SendOutcome.Sent -> {
                                                    if (req.kind == TipKind.TIP && TipAssetLogic.shouldSaveRememberedKasTip(outcome)) {
                                                        KaspaPreferenceManager.saveRememberedTip(
                                                            appCtx,
                                                            AssetAmount(AssetId.KAS, BigInteger.valueOf(amt))
                                                        )
                                                    }
                                                    if (req.kind == TipKind.SEND_IN_CHAT) {
                                                        ChatPaymentStore.recordOutgoing(appCtx, req.recipientPubkey, outcome.record, senderOwner)
                                                        ChatPaymentController.syncAcceptedOutgoing(appCtx, engine.state.value.payments, senderOwner)
                                                    }
                                                    req.onSent?.invoke(outcome.record)
                                                    if (ShellTipSheet.active === req) ShellTipSheet.close()
                                                    ShellToast.show(appCtx.getString(R.string.p5_wallet_sent, KaspaUnit.plain(amt)))
                                                }
                                                is SendOutcome.QueuedOffline -> {
                                                    if (req.kind == TipKind.TIP && TipAssetLogic.shouldSaveRememberedKasTip(outcome)) {
                                                        KaspaPreferenceManager.saveRememberedTip(
                                                            appCtx,
                                                            AssetAmount(AssetId.KAS, BigInteger.valueOf(amt))
                                                        )
                                                    }
                                                    if (req.kind == TipKind.SEND_IN_CHAT) {
                                                        ChatPaymentStore.recordOutgoing(appCtx, req.recipientPubkey, outcome.record, senderOwner)
                                                        ChatPaymentController.notifyVerifiedNearbyOfflinePending(
                                                            appCtx,
                                                            req.recipientPubkey,
                                                            outcome.record,
                                                            senderOwner
                                                        )
                                                    } else if (req.kind == TipKind.TIP && req.recipientPubkey.isNotBlank()) {
                                                        ChatPaymentController.notifyVerifiedNearbyTip(
                                                            context = appCtx,
                                                            recipientPubkey = req.recipientPubkey,
                                                            amountSompi = outcome.record.amountSompi,
                                                            txId = outcome.record.txId,
                                                            address = outcome.record.toAddress,
                                                            fromAddress = outcome.record.fromAddress,
                                                            pendingOffline = true,
                                                            ownerPubkey = senderOwner
                                                        )
                                                    }
                                                    req.onSent?.invoke(outcome.record)
                                                    if (ShellTipSheet.active === req) ShellTipSheet.close()
                                                    ShellToast.show(queuedMsg)
                                                }
                                                is SendOutcome.OutcomeUnknown -> {
                                                    if (req.kind == TipKind.TIP && TipAssetLogic.shouldSaveRememberedKasTip(outcome)) {
                                                        KaspaPreferenceManager.saveRememberedTip(
                                                            appCtx,
                                                            AssetAmount(AssetId.KAS, BigInteger.valueOf(amt))
                                                        )
                                                    }
                                                    if (req.kind == TipKind.SEND_IN_CHAT) {
                                                        ChatPaymentStore.recordOutgoing(appCtx, req.recipientPubkey, outcome.record, senderOwner)
                                                    }
                                                    req.onSent?.invoke(outcome.record)
                                                    if (ShellTipSheet.active === req) ShellTipSheet.close()
                                                    ShellToast.show(checkingMsg)
                                                }
                                                is SendOutcome.Failed -> {
                                                    ShellToast.show(outcome.message)
                                                }
                                            }
                                        }
                                    } finally {
                                        localSending = false
                                    }
                                }
                                if (launched == null) {
                                    localSending = false
                                }
                            } else {
                                val eng = baseEngine ?: return@TipActions
                                val destAddr = destBaseAddress ?: return@TipActions
                                val tipAmount = activeBaseAmount ?: return@TipActions
                                if (!canSendBaseNow) return@TipActions

                                val normPub = req.recipientPubkey.trim().lowercase()
                                val currentProfile = if (normPub.isNotEmpty()) FeedNetwork.profiles.value[normPub] else null
                                if (currentProfile != null) {
                                    val currentBase = TipAssetLogic.eligibleBaseAddress(currentProfile)
                                    if (currentBase == null) {
                                        ShellToast.show(baseAddressRemovedMsg)
                                        return@TipActions
                                    }
                                    if (!currentBase.equals(destAddr, ignoreCase = true)) {
                                        baseAddressChangeConfirmed = false
                                        return@TipActions
                                    }
                                }
                                if (baseAddressChanged && !baseAddressChangeConfirmed) {
                                    baseAddressChangeConfirmed = true
                                    return@TipActions
                                }

                                val expectedAccountPubkey = account.publicKeyHex?.trim()?.lowercase().orEmpty()
                                if (expectedAccountPubkey.isEmpty()) return@TipActions
                                val appCtx = context.applicationContext
                                val tipPostId = if (isChatSend) null else req.postId
                                val sendAsset = selectedAsset
                                val fallbackUsdcRef = effectiveUsdcQuote

                                baseFailureText = null
                                localSending = true
                                val launched = WalletSendScope.tryLaunchExclusiveSend(postId = tipPostId) {
                                    try {
                                        executeBaseTipSend(
                                            appContext = appCtx,
                                            engine = eng,
                                            priceClient = priceClient,
                                            toAddress = destAddr,
                                            amount = tipAmount,
                                            recipientPubkey = req.recipientPubkey,
                                            postId = tipPostId,
                                            expectedAccountPubkey = expectedAccountPubkey,
                                            sendKind = if (isChatSend) BaseSendKind.CHAT_PAY else BaseSendKind.TIP,
                                            fallbackUsdcReferenceQuote = fallbackUsdcRef,
                                            onFreshQuote = { freshQuote, freshRefQuote ->
                                                if (ShellTipSheet.active === req) {
                                                    baseQuotedFee = TipBaseQuotedFee(sendAsset, destAddr, freshQuote)
                                                    if (freshRefQuote != null) usdcRefFeeQuote = freshRefQuote
                                                }
                                            },
                                            onQuoteFailed = { errMsg ->
                                                if (ShellTipSheet.active === req) {
                                                    baseFailureText = errMsg
                                                } else {
                                                    ShellToast.show(errMsg)
                                                }
                                            },
                                            onBlocked = { blockMsg, _ ->
                                                if (ShellTipSheet.active === req) {
                                                    baseFailureText = blockMsg
                                                } else {
                                                    ShellToast.show(blockMsg)
                                                }
                                            },
                                            onUnavailable = { wipedMsg ->
                                                if (ShellTipSheet.active === req) {
                                                    baseFailureText = wipedMsg
                                                } else {
                                                    ShellToast.show(wipedMsg)
                                                }
                                            },
                                            onOutcome = { decision ->
                                                if (decision.closeSheet) {
                                                    if (ShellTipSheet.active === req) ShellTipSheet.close()
                                                    decision.toastMessage?.let(ShellToast::show)
                                                } else {
                                                    val err = decision.inlineError
                                                    if (err != null) {
                                                        if (ShellTipSheet.active === req) {
                                                            baseFailureText = err
                                                        } else {
                                                            ShellToast.show(err)
                                                        }
                                                    }
                                                }
                                            }
                                        )
                                    } finally {
                                        localSending = false
                                    }
                                }
                                if (launched == null) {
                                    localSending = false
                                }
                            }
                        },
                        onAddKas = {
                            ShellTipSheet.close()
                            if (inAppAddress.isNullOrBlank()) {
                                ShellToast.show(addressUnavailableMsg)
                            } else {
                                receiveNetwork = ReceiveNetwork.KAS
                                showReceive = true
                            }
                        },
                        onAddFunds = {
                            ShellTipSheet.close()
                            receiveNetwork = if (selectedAsset == AssetId.KAS) {
                                ReceiveNetwork.KAS
                            } else {
                                ReceiveNetwork.BASE
                            }
                            showReceive = true
                        },
                        onUseWalletApp = {
                            if (kasAddressRemoved || destKasAddress == null) {
                                ShellToast.show(addressRemovedMsg)
                                return@TipActions
                            }
                            val normPub = req.recipientPubkey.trim().lowercase()
                            val currentProfile = if (normPub.isNotEmpty()) FeedNetwork.profiles.value[normPub] else null
                            if (currentProfile != null) {
                                val currentAddr = if (isChatSend) {
                                    currentProfile.kaspaAddress?.takeIf { KaspaAddress.isValid(it) }
                                } else {
                                    TipAssetLogic.eligibleKaspaAddress(currentProfile)
                                }
                                if (currentAddr == null) {
                                    ShellToast.show(addressRemovedMsg)
                                    return@TipActions
                                }
                                if (!currentAddr.equals(destKasAddress, ignoreCase = true)) {
                                    addressChangeConfirmed = false
                                    return@TipActions
                                }
                            }
                            if (kasAddressChanged && !addressChangeConfirmed) {
                                addressChangeConfirmed = true
                                return@TipActions
                            }
                            val amt = parsedKasAmount ?: 100_000_000L
                            CurrentKaspaTipSender.send(context, KaspaTipRequest(destKasAddress, amt))
                            ShellTipSheet.close()
                        },
                        onFixRadio = { NearbyRadio.onFix?.invoke() }
                    )
                )
            }
        }

        ReceiveSheetOverlay(
            visible = showReceive,
            address = inAppAddress,
            onDismiss = {
                showReceive = false
                if (receiveNetwork == ReceiveNetwork.BASE && baseAvailable) {
                    BaseWalletRuntime.triggerBackgroundRefresh(context.applicationContext, force = true)
                }
            },
            baseAddress = ownBaseAddress,
            initialNetwork = receiveNetwork,
            showNetworkPicker = true
        )
    }
}
